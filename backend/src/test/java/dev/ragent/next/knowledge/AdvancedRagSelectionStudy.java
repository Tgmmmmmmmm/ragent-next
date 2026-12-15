package dev.ragent.next.knowledge;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import dev.ragent.next.knowledge.AdvancedRagEvaluation.Metrics;
import dev.ragent.next.knowledge.AdvancedRagEvaluation.RequiredFact;
import dev.ragent.next.knowledge.AdvancedRagEvaluation.SupportRange;
import dev.ragent.next.knowledge.AdvancedRagScoring.ChunkId;
import dev.ragent.next.knowledge.AdvancedRagScoring.ResearchChunk;
import dev.ragent.next.knowledge.AdvancedRagScoring.ScoredChunk;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class AdvancedRagSelectionStudy {

	static final String VERSION = "1.1";
	static final String DATASET_SHA256 =
			"e4390c8c9bb364431ec70f65de29da933cb4c8df428cdeeb8e4f44739d7bdb0a";
	static final String EXECUTION_RULES_SHA256 =
			"89a478cc30fa153f65e047ee526219cd92dffcc1a773849d725fb42b15a928b3";
	static final String RULES_SHA256 =
			"5b965bf80aab8312c39aae3cd76547ab48112c45db1039cd7aea1776b7854c64";
	static final String DETAILS_SHA256 =
			"085ce4bb98afaaf70d9fbb37c428e2068aa8d50e891875ff3c179e82c53609f7";
	static final String REVIEW_NOTES_SHA256 =
			"2afd2774685b3bbf2cd45351e6220820924251e60e43720de962f92b376aa063";
	static final String DATASET_RESOURCE =
			"/rag/research/f18/selection-v1.1/selection-dataset-v1.json";
	static final String MANIFEST_RESOURCE =
			"/rag/research/f18/selection-v1.1/selection-manifest.json";
	static final String EXECUTION_RULES_RESOURCE =
			"/rag/research/f18/selection-v1.1/selection-execution-rules-v1.1.json";
	static final String MODEL = "qwen3-embedding:0.6b";
	static final String MODEL_DIGEST =
			"ac6da0dfba84a81fdbfbaf330198c33cd77c4cdfc53e8bc50eb581914a15621d";
	static final int DIMENSIONS = 1024;
	static final int BATCH_SIZE = 4;
	static final int MAX_EMBED_REQUESTS = 72;
	static final int MAX_TAGS_REQUESTS = 1;
	private static final String ROOT = "/rag/research/f18/selection-v1.1/";
	private static final ObjectMapper MAPPER = new ObjectMapper();
	private static final Comparator<ScoredChunk> DENSE_ORDER =
			Comparator.comparingDouble(ScoredChunk::score)
				.reversed()
				.thenComparing(item -> item.chunk().id());

	private AdvancedRagSelectionStudy() {
	}

	static Fixture load() throws Exception {
		ResourceFile datasetFile = resource(DATASET_RESOURCE);
		ResourceFile manifestFile = resource(MANIFEST_RESOURCE);
		ResourceFile executionRulesFile = resource(EXECUTION_RULES_RESOURCE);
		ResourceFile rulesFile = resource(ROOT + "selection-rules-candidate.md");
		ResourceFile detailsFile = resource(ROOT + "static-validation-details.json");
		ResourceFile reviewNotesFile =
				resource(ROOT + "offline-review-notes-v1.1.json");
		requireHash("dataset", datasetFile, DATASET_SHA256);
		requireHash("execution rules", executionRulesFile, EXECUTION_RULES_SHA256);
		requireHash("candidate rules", rulesFile, RULES_SHA256);
		requireHash("static details", detailsFile, DETAILS_SHA256);
		requireHash("review notes", reviewNotesFile, REVIEW_NOTES_SHA256);

		JsonNode dataset = MAPPER.readTree(datasetFile.bytes());
		JsonNode manifest = MAPPER.readTree(manifestFile.bytes());
		JsonNode executionRules = MAPPER.readTree(executionRulesFile.bytes());
		JsonNode details = MAPPER.readTree(detailsFile.bytes());
		require("f18-business-selection-v1.1".equals(
					dataset.path("datasetId").asText())
				&& dataset.path("datasetId").asText().equals(manifest.path("datasetId").asText())
				&& dataset.path("datasetId").asText().equals(
						executionRules.path("datasetId").asText())
				&& dataset.path("datasetId").asText().equals(
						details.path("datasetId").asText()),
				"Selection v1.1 dataset ids must agree");
		require(DATASET_SHA256.equals(manifest.path("datasetSha256").asText()),
				"Manifest dataset hash does not match");
		require(DATASET_SHA256.equals(details.path("datasetSha256").asText()),
				"Static details dataset hash does not match");

		Map<String, Document> documents = parseDocuments(dataset);
		List<Question> questions = parseQuestions(dataset, documents);
		Map<String, List<KnowledgeChunk>> chunks = chunk(documents);
		List<ResearchChunk> corpus = researchChunks(chunks);
		Rules rules = parseRules(executionRules);
		validatePackage(dataset, manifest, details, documents, questions, chunks, corpus, rules);
		return new Fixture(datasetFile, manifestFile, executionRulesFile, detailsFile,
				manifest, executionRules, rules, documents, questions, chunks, corpus);
	}

	static Evaluation evaluate(Fixture fixture, Question question,
			List<ScoredChunk> denseSorted) {
		require(denseSorted.size() == fixture.corpus().size(),
				"Dense scoring must contain the complete legal corpus");
		long bm25Started = System.nanoTime();
		List<ScoredChunk> bm25 = AdvancedRagScoring.bm25(fixture.corpus(),
				question.question(), fixture.rules().bm25K1(), fixture.rules().bm25B(),
				fixture.rules().maxBm25Depth());
		long bm25Nanos = System.nanoTime() - bm25Started;
		Map<String, Outcome> outcomes = new LinkedHashMap<>();
		List<ScoredChunk> bm25Pool = take(bm25, 20);
		long rrfNanos = 0;
		for (Config config : fixture.rules().configs()) {
			Outcome outcome = switch (config.kind()) {
				case "dense" -> denseOutcome(fixture, question, config, denseSorted);
				case "bm25" -> bm25Outcome(fixture, question, config, bm25);
				case "hybrid" -> {
					List<ScoredChunk> densePool = take(denseSorted, config.denseDepth());
					long started = System.nanoTime();
					List<ScoredChunk> fused = AdvancedRagScoring.reciprocalRankFusion(
							List.of(densePool, bm25Pool),
							List.of(fixture.rules().denseWeight(),
									fixture.rules().bm25Weight()),
							fixture.rules().rrfK(), config.finalTopK());
					rrfNanos = System.nanoTime() - started;
					yield new Outcome(config, densePool.size() + bm25Pool.size(),
							uniqueCount(concat(densePool, bm25Pool)),
							ranked(fused, denseSorted, bm25, densePool, bm25Pool),
							metrics(fixture, question, concat(densePool, bm25Pool), fused),
							missReasons(fixture, question,
									unique(concat(densePool, bm25Pool)), fused));
				}
				default -> throw new IllegalArgumentException(
						"Unknown Selection config kind: " + config.kind());
			};
			outcomes.put(config.id(), outcome);
		}
		return new Evaluation(Map.copyOf(outcomes), bm25Nanos, rrfNanos);
	}

	private static Outcome denseOutcome(Fixture fixture, Question question, Config config,
			List<ScoredChunk> denseSorted) {
		List<ScoredChunk> pool = take(denseSorted, config.denseDepth());
		List<ScoredChunk> finalRanking = take(pool, config.finalTopK());
		return new Outcome(config, pool.size(), uniqueCount(pool),
				ranked(finalRanking, denseSorted, null, pool, List.of()),
				metrics(fixture, question, pool, finalRanking),
				missReasons(fixture, question, unique(pool), finalRanking));
	}

	private static Outcome bm25Outcome(Fixture fixture, Question question, Config config,
			List<ScoredChunk> bm25) {
		List<ScoredChunk> finalRanking = take(bm25, config.bm25Depth());
		return new Outcome(config, finalRanking.size(), uniqueCount(finalRanking),
				ranked(finalRanking, null, bm25, List.of(), finalRanking),
				metrics(fixture, question, finalRanking, finalRanking),
				missReasons(fixture, question, unique(finalRanking), finalRanking));
	}

	private static Metrics metrics(Fixture fixture, Question question,
			List<ScoredChunk> pool, List<ScoredChunk> finalRanking) {
		if (question.requiredFacts().isEmpty()) {
			return null;
		}
		return AdvancedRagEvaluation.evaluate(fixture.corpus(),
				pool.stream().map(ScoredChunk::chunk).toList(),
				finalRanking.stream().map(ScoredChunk::chunk).toList(),
				question.requiredFacts());
	}

	private static Map<String, String> missReasons(Fixture fixture, Question question,
			List<ScoredChunk> pool, List<ScoredChunk> finalRanking) {
		if (question.requiredFacts().isEmpty()) {
			return Map.of();
		}
		Set<String> covered = AdvancedRagEvaluation.coveredFactIds(
				finalRanking.stream().map(ScoredChunk::chunk).toList(),
				question.requiredFacts());
		Set<String> poolCovered = AdvancedRagEvaluation.coveredFactIds(
				pool.stream().map(ScoredChunk::chunk).toList(),
				question.requiredFacts());
		Map<String, String> reasons = new LinkedHashMap<>();
		for (RequiredFact fact : question.requiredFacts()) {
			if (!covered.contains(fact.id())) {
				reasons.put(fact.id(), poolCovered.contains(fact.id())
						? "candidate_to_context_loss"
						: "candidate_miss");
			}
		}
		return Map.copyOf(reasons);
	}

	private static List<RankedCandidate> ranked(List<ScoredChunk> finalRanking,
			List<ScoredChunk> dense, List<ScoredChunk> bm25,
			List<ScoredChunk> densePool, List<ScoredChunk> bm25Pool) {
		List<RankedCandidate> result = new ArrayList<>();
		for (ScoredChunk item : finalRanking) {
			ChunkId id = item.chunk().id();
			result.add(new RankedCandidate(item.chunk(), item.score(),
					densePool.stream().anyMatch(value -> value.chunk().id().equals(id))
						? rankOf(dense, id) : null,
					bm25Pool.stream().anyMatch(value -> value.chunk().id().equals(id))
						? rankOf(bm25, id) : null));
		}
		return List.copyOf(result);
	}

	private static Integer rankOf(List<ScoredChunk> ranking, ChunkId id) {
		if (ranking == null) {
			return null;
		}
		for (int index = 0; index < ranking.size(); index++) {
			if (ranking.get(index).chunk().id().equals(id)) {
				return index + 1;
			}
		}
		return null;
	}

	private static Map<String, Document> parseDocuments(JsonNode dataset) throws Exception {
		Map<String, Document> documents = new LinkedHashMap<>();
		for (JsonNode node : dataset.path("documents")) {
			String id = requiredText(node, "id");
			String filename = requiredText(node, "filename");
			String text = requiredText(node, "text");
			String textSha256 = requiredText(node, "textSha256");
			ResourceFile markdown = resource(ROOT + "documents/" + filename);
			require(markdown.sha256().equals(textSha256),
					"Markdown hash mismatch: " + id);
			require(Arrays.equals(markdown.bytes(), text.getBytes(StandardCharsets.UTF_8)),
					"Markdown bytes differ from dataset: " + id);
			KnowledgeFilePolicy.ValidatedFile validated =
					KnowledgeFilePolicy.validate(filename, markdown.bytes());
			require(validated.sha256().equals(textSha256),
					"Upload policy hash mismatch: " + id);
			Document previous = documents.put(id,
					new Document(id, filename, text, textSha256));
			require(previous == null, "Duplicate document id: " + id);
		}
		return Map.copyOf(documents);
	}

	private static List<Question> parseQuestions(JsonNode dataset,
			Map<String, Document> documents) {
		List<Question> questions = new ArrayList<>();
		Set<String> ids = new LinkedHashSet<>();
		for (JsonNode node : dataset.path("questions")) {
			String id = requiredText(node, "id");
			require(ids.add(id), "Duplicate question id: " + id);
			boolean answerable = node.path("answerable").asBoolean();
			List<Fact> facts = new ArrayList<>();
			Set<String> factIds = new LinkedHashSet<>();
			for (JsonNode factNode : node.path("requiredFacts")) {
				String factId = requiredText(factNode, "id");
				require(factIds.add(factId), "Duplicate fact id: " + id + "/" + factId);
				List<SupportRange> alternatives = new ArrayList<>();
				for (JsonNode support : factNode.path("alternatives")) {
					String documentId = requiredText(support, "documentId");
					Document document = documents.get(documentId);
					require(document != null, "Unknown support document: " + documentId);
					require(requiredText(support, "documentSha256")
						.equals(document.textSha256()),
							"Support document hash mismatch: " + id + "/" + factId);
					int start = support.path("startOffset").asInt(-1);
					int end = support.path("endOffset").asInt(-1);
					String quote = requiredText(support, "quote");
					require(codePointSubstring(document.text(), start, end).equals(quote),
							"Support offset mismatch: " + id + "/" + factId);
					alternatives.add(new SupportRange(documentId, start, end, quote));
				}
				require(!alternatives.isEmpty(), "Fact has no support: " + id + "/" + factId);
				facts.add(new Fact(factId, requiredText(factNode, "statement"),
						factNode.path("critical").asBoolean(),
						new RequiredFact(factId, List.copyOf(alternatives))));
			}
			require(answerable == !facts.isEmpty(),
					"Answerable boundary mismatch: " + id);
			if (!answerable) {
				require(!requiredText(node, "groundTruth").isBlank(),
						"No-answer ground truth is required: " + id);
				require(!requiredText(node, "unanswerableReason").isBlank(),
						"No-answer reason is required: " + id);
			}
			for (JsonNode optional : node.path("optionalDocumentIds")) {
				require(documents.containsKey(optional.asText()),
						"Unknown optional document: " + optional.asText());
			}
			questions.add(new Question(id, requiredText(node, "category"),
					requiredText(node, "difficulty"), requiredText(node, "language"),
					requiredText(node, "question"), requiredText(node, "groundTruth"),
					answerable, List.copyOf(facts)));
		}
		return List.copyOf(questions);
	}

	private static Map<String, List<KnowledgeChunk>> chunk(
			Map<String, Document> documents) {
		KnowledgeChunker chunker = new KnowledgeChunker(600, 800, 80);
		Map<String, List<KnowledgeChunk>> chunks = new LinkedHashMap<>();
		for (Document document : documents.values()) {
			List<KnowledgeChunk> documentChunks = chunker.chunk(document.text());
			for (KnowledgeChunk chunk : documentChunks) {
				require(codePointSubstring(document.text(), chunk.startOffset(),
						chunk.endOffset()).equals(chunk.text()),
						"Chunk offset mismatch: " + document.id());
			}
			chunks.put(document.id(), List.copyOf(documentChunks));
		}
		return Map.copyOf(chunks);
	}

	private static List<ResearchChunk> researchChunks(
			Map<String, List<KnowledgeChunk>> chunksByDocument) {
		List<ResearchChunk> chunks = new ArrayList<>();
		for (Map.Entry<String, List<KnowledgeChunk>> entry : chunksByDocument.entrySet()) {
			for (KnowledgeChunk chunk : entry.getValue()) {
				chunks.add(new ResearchChunk(new ChunkId(entry.getKey(),
						chunk.startOffset(), chunk.endOffset()), chunk.text()));
			}
		}
		return List.copyOf(chunks);
	}

	private static Rules parseRules(JsonNode root) {
		require("NOT_GRANTED".equals(root.path("authorization").asText()),
				"Checkpoint C execution is not authorized");
		require(MODEL.equals(root.path("model").path("name").asText()),
				"Unexpected Selection model");
		require(MODEL_DIGEST.equals(root.path("model").path("digest").asText()),
				"Unexpected Selection model digest");
		require(DIMENSIONS == root.path("model").path("dimensions").asInt(),
				"Unexpected Selection dimensions");
		require(BATCH_SIZE == root.path("model").path("batchSize").asInt(),
				"Unexpected Selection batch size");
		require(MAX_EMBED_REQUESTS == root.path("embedding")
			.path("maximumEmbedRequests").asInt(), "Unexpected Embedding budget");
		List<Config> configs = new ArrayList<>();
		for (JsonNode node : root.path("configs")) {
			String kind = requiredText(node, "kind");
			int denseDepth = switch (kind) {
				case "dense" -> node.path("candidateDepth").asInt();
				case "hybrid" -> node.path("denseCandidateDepth").asInt();
				case "bm25" -> 0;
				default -> throw new IllegalArgumentException("Unknown config kind: " + kind);
			};
			int bm25Depth = switch (kind) {
				case "bm25" -> node.path("candidateDepth").asInt();
				case "hybrid" -> node.path("bm25CandidateDepth").asInt();
				default -> 0;
			};
			configs.add(new Config(requiredText(node, "id"), kind, denseDepth, bm25Depth,
					node.path("finalTopK").asInt()));
		}
		List<String> expectedIds = List.of("C-00", "C-01a", "C-01b", "C-02", "C-03");
		require(configs.stream().map(Config::id).toList().equals(expectedIds),
				"Checkpoint C matrix must be exactly C-00/01a/01b/02/03");
		return new Rules(root.path("scoring").path("bm25").path("k1").asDouble(),
				root.path("scoring").path("bm25").path("b").asDouble(),
				root.path("scoring").path("rrf").path("k").asInt(),
				root.path("scoring").path("rrf").path("denseWeight").asDouble(),
				root.path("scoring").path("rrf").path("bm25Weight").asDouble(),
				List.copyOf(configs));
	}

	private static void validatePackage(JsonNode dataset, JsonNode manifest, JsonNode details,
			Map<String, Document> documents, List<Question> questions,
			Map<String, List<KnowledgeChunk>> chunks, List<ResearchChunk> corpus,
			Rules rules) {
		require(documents.size() == 30, "Expected 30 documents");
		require(questions.size() == 40, "Expected 40 questions");
		require(questions.stream().filter(Question::answerable).count() == 32,
				"Expected 32 answerable questions");
		List<Fact> facts = questions.stream()
			.filter(Question::answerable)
			.flatMap(question -> question.facts().stream())
			.toList();
		require(facts.size() == 68, "Expected 68 facts");
		require(facts.stream().filter(Fact::critical).count() == 17,
				"Expected 17 critical facts");
		require(facts.stream().mapToInt(fact -> fact.required().alternatives().size()).sum()
				== 75, "Expected 75 support intervals");
		require(chunks.values().stream().mapToInt(List::size).sum() == 46,
				"Expected 46 chunks");
		require(corpus.stream().allMatch(chunk -> chunk.text()
			.codePointCount(0, chunk.text().length()) <= 799),
				"Chunk exceeds 799 code points");
		Question s37 = questions.stream().filter(question -> question.id().equals("s37"))
			.findFirst()
			.orElseThrow();
		require(!s37.answerable()
				&& s37.question().equals(
						"我想用 Orbit 8 Pro 搭配第三方 XQ-77 充电器，这个组合实际能协商到多少瓦的充电功率？")
				&& s37.groundTruth().equals(
						"无法确定具体协商功率。Orbit 8 Pro 的额定上限为65W，但缺少 XQ-77 的协议、输出规格和线材资料，不能将额定上限视为实际功率。"),
				"Selection v1.1 s37 decision was not applied");
		for (Question question : questions) {
			for (Fact fact : question.facts()) {
				require(AdvancedRagEvaluation.anyChunkSupportsFact(corpus, fact.required()),
						"Gold fact is not contained by a current chunk: "
								+ question.id() + "/" + fact.id());
			}
		}
		Set<String> declaredFacts = new LinkedHashSet<>();
		for (JsonNode question : details.path("questions")) {
			for (String factId : question.path("supportingChunks").propertyNames()) {
				declaredFacts.add(question.path("questionId").asText() + "/" + factId);
			}
		}
		require(declaredFacts.size() == 68,
				"Static details must bind all 68 facts");
		require(manifest.path("candidateBudget").path("maxEmbedRequests").asInt() == 72,
				"Manifest Embedding budget mismatch");
		require(manifest.path("candidateBudget").path("maxTextCodePoints").asInt() == 31170,
				"Manifest code-point budget mismatch");
		require(manifest.path("candidateBudget").path("maxTextUtf8Bytes").asInt() == 44444,
				"Manifest UTF-8 budget mismatch");
	}

	static Map<String, Long> difficultyCounts(Fixture fixture) {
		return fixture.questions()
			.stream()
			.collect(java.util.stream.Collectors.groupingBy(Question::difficulty,
					java.util.stream.Collectors.counting()));
	}

	static List<String> embeddingInputs(Fixture fixture) {
		List<String> inputs = new ArrayList<>();
		for (List<KnowledgeChunk> chunks : fixture.chunksByDocument().values()) {
			for (KnowledgeChunk chunk : chunks) {
				inputs.add(chunk.text());
			}
		}
		for (Question question : fixture.questions()) {
			inputs.add(question.question().strip());
		}
		String probe = fixture.questions()
			.stream()
			.filter(question -> question.id().equals("s01"))
			.findFirst()
			.orElseThrow()
			.question()
			.strip();
		inputs.add(probe);
		inputs.add(probe);
		return List.copyOf(inputs);
	}

	static int ingestionRequests(Fixture fixture) {
		return fixture.chunksByDocument().values()
			.stream()
			.mapToInt(chunks -> (chunks.size() + BATCH_SIZE - 1) / BATCH_SIZE)
			.sum();
	}

	static List<ScoredChunk> dense(List<ResearchChunk> corpus, List<Double> scores) {
		require(corpus.size() == scores.size(), "Dense score count mismatch");
		List<ScoredChunk> values = new ArrayList<>();
		for (int index = 0; index < corpus.size(); index++) {
			values.add(new ScoredChunk(corpus.get(index), scores.get(index)));
		}
		values.sort(DENSE_ORDER);
		return List.copyOf(values);
	}

	static Promotion promote(Fixture fixture, List<QuestionEvaluation> evaluations) {
		Map<String, CandidateGate> gates = new LinkedHashMap<>();
		int baselineAllEvidence = allEvidence(evaluations, "C-00");
		int baselineCoveredFacts = coveredFacts(evaluations, "C-00");
		for (String candidateId : List.of("C-02", "C-03")) {
			int candidateAllEvidence = allEvidence(evaluations, candidateId);
			int candidateCoveredFacts = coveredFacts(evaluations, candidateId);
			int restoredIncomplete = 0;
			int newBasicFailures = 0;
			int newCriticalFactLosses = 0;
			for (QuestionEvaluation evaluation : evaluations) {
				Question question = evaluation.question();
				if (!question.answerable()) {
					continue;
				}
				Metrics baseline = evaluation.baseline();
				Metrics candidate = evaluation.candidate(candidateId).metrics();
				require(baseline != null && candidate != null,
						"Answerable metrics are required for promotion");
				if (!baseline.factAllEvidence() && candidate.factAllEvidence()) {
					restoredIncomplete++;
				}
				if ("basic".equals(question.category())
						&& baseline.factAllEvidence() && !candidate.factAllEvidence()) {
					newBasicFailures++;
				}
				for (Fact fact : question.facts()) {
					if (fact.critical()
							&& baseline.coveredFactIds().contains(fact.id())
							&& !candidate.coveredFactIds().contains(fact.id())) {
						newCriticalFactLosses++;
					}
				}
			}
			boolean passed = restoredIncomplete >= 2
					&& candidateAllEvidence >= baselineAllEvidence
					&& candidateCoveredFacts >= baselineCoveredFacts
					&& newBasicFailures == 0
					&& newCriticalFactLosses == 0;
			gates.put(candidateId, new CandidateGate(candidateId, passed,
					restoredIncomplete, baselineAllEvidence, candidateAllEvidence,
					baselineCoveredFacts, candidateCoveredFacts, newBasicFailures,
					newCriticalFactLosses));
		}
		boolean denseSaturated = baselineAllEvidence == 32;
		int hybridCoverageAdvantage = denseSaturated
				? 0
				: coverageAdvantage(evaluations, "C-03", "C-02");
		String decision;
		if (denseSaturated) {
			decision = "KEEP_DENSE_DUE_TO_SATURATION";
		}
		else if (!gates.get("C-02").passed() && !gates.get("C-03").passed()) {
			decision = "KEEP_DENSE_NO_PROMOTION_GATE_PASSED";
		}
		else if (!gates.get("C-03").passed()) {
			decision = "BM25_ONLY_PASSED";
		}
		else if (!gates.get("C-02").passed()) {
			decision = "HYBRID_PASSED";
		}
		else if (hybridCoverageAdvantage == 0) {
			decision = "PREFER_BM25_NO_HYBRID_COVERAGE_ADVANTAGE";
		}
		else {
			decision = "BOTH_PASS_HYBRID_EXTRA_COVERAGE_REQUIRES_DECISION";
		}
		return new Promotion(denseSaturated, baselineAllEvidence, baselineCoveredFacts,
				Map.copyOf(gates), hybridCoverageAdvantage, decision);
	}

	private static int allEvidence(List<QuestionEvaluation> evaluations, String configId) {
		return (int) evaluations.stream()
			.filter(evaluation -> evaluation.question().answerable())
			.filter(evaluation -> evaluation.candidate(configId).metrics()
				.factAllEvidence())
			.count();
	}

	private static int coveredFacts(List<QuestionEvaluation> evaluations, String configId) {
		return evaluations.stream()
			.filter(evaluation -> evaluation.question().answerable())
			.mapToInt(evaluation -> evaluation.candidate(configId).metrics()
				.coveredFacts())
			.sum();
	}

	private static int coverageAdvantage(List<QuestionEvaluation> evaluations,
			String candidateId, String baselineId) {
		int advantage = 0;
		for (QuestionEvaluation evaluation : evaluations) {
			if (!evaluation.question().answerable()) {
				continue;
			}
			Metrics candidate = evaluation.candidate(candidateId).metrics();
			Metrics baseline = evaluation.candidate(baselineId).metrics();
			if (candidate.factAllEvidence() && !baseline.factAllEvidence()) {
				advantage++;
			}
			advantage += (int) candidate.coveredFactIds()
				.stream()
				.filter(fact -> !baseline.coveredFactIds().contains(fact))
				.count();
		}
		return advantage;
	}

	private static List<ScoredChunk> concat(List<ScoredChunk> left,
			List<ScoredChunk> right) {
		List<ScoredChunk> result = new ArrayList<>(left);
		result.addAll(right);
		return List.copyOf(result);
	}

	private static List<ScoredChunk> unique(List<ScoredChunk> values) {
		Map<ChunkId, ScoredChunk> unique = new LinkedHashMap<>();
		for (ScoredChunk value : values) {
			unique.putIfAbsent(value.chunk().id(), value);
		}
		return List.copyOf(unique.values());
	}

	private static int uniqueCount(List<ScoredChunk> values) {
		return unique(values).size();
	}

	private static List<ScoredChunk> take(List<ScoredChunk> values, int limit) {
		return List.copyOf(values.subList(0, Math.min(limit, values.size())));
	}

	private static String codePointSubstring(String text, int start, int end) {
		int total = text.codePointCount(0, text.length());
		require(start >= 0 && end > start && end <= total, "Invalid code-point range");
		int begin = text.offsetByCodePoints(0, start);
		return text.substring(begin, text.offsetByCodePoints(begin, end - start));
	}

	private static ResourceFile resource(String path) throws IOException {
		try (InputStream stream = AdvancedRagSelectionStudy.class.getResourceAsStream(path)) {
			require(stream != null, "Missing test resource: " + path);
			byte[] bytes = stream.readAllBytes();
			return new ResourceFile(bytes, sha256(bytes));
		}
	}

	private static String sha256(byte[] bytes) {
		try {
			return HexFormat.of().formatHex(
					MessageDigest.getInstance("SHA-256").digest(bytes));
		}
		catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException(exception);
		}
	}

	private static void requireHash(String name, ResourceFile file, String expected) {
		require(expected.equals(file.sha256()), name + " hash mismatch");
	}

	private static String requiredText(JsonNode node, String field) {
		String value = node.path(field).asText("");
		require(!value.isBlank(), "Missing required text: " + field);
		return value;
	}

	private static void require(boolean condition, String message) {
		if (!condition) {
			throw new IllegalArgumentException(message);
		}
	}

	record ResourceFile(byte[] bytes, String sha256) {
	}

	record Document(String id, String filename, String text, String textSha256) {
	}

	record Fact(String id, String statement, boolean critical, RequiredFact required) {
	}

	record Question(String id, String category, String difficulty, String language,
			String question, String groundTruth, boolean answerable, List<Fact> facts) {

		List<RequiredFact> requiredFacts() {
			return facts.stream().map(Fact::required).toList();
		}
	}

	record Config(String id, String kind, int denseDepth, int bm25Depth, int finalTopK) {
	}

	record Rules(double bm25K1, double bm25B, int rrfK, double denseWeight,
			double bm25Weight, List<Config> configs) {

		private int maxBm25Depth() {
			return configs.stream().mapToInt(Config::bm25Depth).max().orElse(20);
		}
	}

	record RankedCandidate(ResearchChunk chunk, double score, Integer denseRank,
			Integer bm25Rank) {
	}

	record Outcome(Config config, int candidateRaw, int candidateUnique,
			List<RankedCandidate> finalRanking, Metrics metrics,
			Map<String, String> missReasons) {
	}

	record Evaluation(Map<String, Outcome> outcomesByConfig, long bm25Nanos,
			long rrfNanos) {
	}

	record QuestionEvaluation(Question question, Evaluation baselineEvaluation) {

		Outcome candidate(String configId) {
			Outcome outcome = baselineEvaluation.outcomesByConfig().get(configId);
			require(outcome != null, "Missing config outcome: " + configId);
			return outcome;
		}

		Metrics baseline() {
			return candidate("C-00").metrics();
		}
	}

	record CandidateGate(String candidateId, boolean passed, int restoredIncomplete,
			int baselineAllEvidence, int candidateAllEvidence, int baselineCoveredFacts,
			int candidateCoveredFacts, int newBasicFailures, int newCriticalFactLosses) {
	}

	record Promotion(boolean denseSaturated, int baselineAllEvidence,
			int baselineCoveredFacts, Map<String, CandidateGate> gates,
			int hybridCoverageAdvantage, String decision) {
	}

	record Fixture(ResourceFile datasetFile, ResourceFile manifestFile,
			ResourceFile executionRulesFile, ResourceFile detailsFile, JsonNode manifest,
			JsonNode executionRules, Rules rules, Map<String, Document> documents,
			List<Question> questions, Map<String, List<KnowledgeChunk>> chunksByDocument,
			List<ResearchChunk> corpus) {
	}
}
