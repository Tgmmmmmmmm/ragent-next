package dev.ragent.next.knowledge;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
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
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

final class AdvancedRagOfflineStudy {

	static final String CALIBRATION_RESOURCE =
			"/rag/research/f18/f18-advanced-rag-calibration-v1.json";
	static final String RULES_RESOURCE =
			"/rag/research/f18/f18-advanced-rag-offline-rules-v1.json";
	static final String MANIFEST_RESOURCE =
			"/rag/research/f18/f18-offline-study-manifest-v1.json";
	static final String BASE_COMMIT = "ec883606389fde776b94badf7772dac174334f8c";
	private static final ObjectMapper MAPPER = new ObjectMapper();

	private AdvancedRagOfflineStudy() {
	}

	static ObjectNode run(String sourceCommit, String command) throws Exception {
		ResourceFile datasetFile = resource(CALIBRATION_RESOURCE);
		ResourceFile rulesFile = resource(RULES_RESOURCE);
		JsonNode dataset = MAPPER.readTree(datasetFile.bytes());
		JsonNode rules = MAPPER.readTree(rulesFile.bytes());
		validateFrozenDataset(dataset);

		Map<String, Document> documents = parseDocuments(dataset);
		List<Question> questions = parseQuestions(dataset, documents);
		StudyRules studyRules = parseRules(rules);
		ChunkedCorpus chunked = chunk(documents, studyRules);

		Map<String, Aggregate> aggregates = new LinkedHashMap<>();
		Map<String, Map<String, Outcome>> outcomesByQuestion = new LinkedHashMap<>();
		for (StudyConfig config : studyRules.configs()) {
			aggregates.put(config.id(), new Aggregate());
		}

		for (Question question : questions) {
			QueryScores scores = scoreQuery(chunked.corpus(), question.question(), studyRules);
			Map<String, Outcome> outcomes = new LinkedHashMap<>();
			for (StudyConfig config : studyRules.configs()) {
				Outcome outcome = execute(config, scores, chunked.corpus(), question.requiredFacts(),
						studyRules);
				outcomes.put(config.id(), outcome);
				aggregates.get(config.id()).add(question, outcome);
			}
			outcomesByQuestion.put(question.id(), outcomes);
		}

		ObjectNode report = MAPPER.createObjectNode();
		report.put("schemaVersion", 1);
		report.put("study", "F-18 Advanced RAG Research & Eval");
		report.put("checkpoint", "A");
		report.put("status", "OFFLINE_READY");
		report.put("descriptiveStatusNotDone", true);
		report.put("scope",
				"No-model offline calibration on synthetic fixtures; synthetic dense vectors are not real model embeddings");
		report.put("baseCommit", BASE_COMMIT);
		report.put("sourceCommit", sourceCommit);
		report.put("command", command);
		report.put("datasetSha256", datasetFile.sha256());
		report.put("rulesSha256", rulesFile.sha256());
		report.set("chunking", chunkingReport(studyRules, chunked));
		report.put("syntheticDense",
				"Deterministic signed token-hash cosine surrogate; validates mechanics only and proves no real semantic benefit");
		report.set("historicalBoundary", historicalBoundary());
		report.set("configSummaries", configSummaries(studyRules, aggregates));
		report.set("questions", questionResults(questions, studyRules, outcomesByQuestion,
				chunked.corpus()));
		report.set("comparisons", comparisons(studyRules, questions, outcomesByQuestion));
		report.set("notRun", notRun());
		report.set("checkpointBRequest", checkpointBRequest(chunked, questions, studyRules,
				datasetFile.sha256()));
		return report;
	}

	public static void main(String[] args) throws Exception {
		ObjectMapper mapper = new ObjectMapper();
		String report = mapper.writerWithDefaultPrettyPrinter()
			.writeValueAsString(run(args.length > 0 ? args[0] : "LOCAL_WORKTREE",
					args.length > 1 ? args[1] : "java AdvancedRagOfflineStudy"));
		System.out.println(report);
	}

	private static void validateFrozenDataset(JsonNode dataset) {
		if (!dataset.path("frozen").asBoolean()) {
			throw new IllegalArgumentException("F-18 calibration dataset must be frozen");
		}
		if (!"f18-advanced-rag-calibration-v1".equals(dataset.path("datasetId").asText())) {
			throw new IllegalArgumentException("Unexpected F-18 calibration dataset id");
		}
	}

	private static Map<String, Document> parseDocuments(JsonNode dataset) {
		Map<String, Document> documents = new LinkedHashMap<>();
		for (JsonNode node : dataset.path("documents")) {
			String id = requiredText(node, "id");
			String filename = requiredText(node, "filename");
			String text = requiredText(node, "text");
			String declaredHash = requiredText(node, "textSha256");
			String actualHash = sha256(text.getBytes(StandardCharsets.UTF_8));
			if (!declaredHash.equals(actualHash)) {
				throw new IllegalArgumentException("Document text hash mismatch: " + id);
			}
			if (documents.put(id, new Document(id, filename, text, actualHash)) != null) {
				throw new IllegalArgumentException("Duplicate document id: " + id);
			}
		}
		if (documents.size() != 8) {
			throw new IllegalArgumentException("Frozen calibration must contain 8 documents");
		}
		return documents;
	}

	private static List<Question> parseQuestions(JsonNode dataset,
			Map<String, Document> documents) {
		List<Question> questions = new ArrayList<>();
		Set<String> ids = new LinkedHashSet<>();
		int answerable = 0;
		int noAnswer = 0;
		for (JsonNode node : dataset.path("questions")) {
			String id = requiredText(node, "id");
			if (!ids.add(id)) {
				throw new IllegalArgumentException("Duplicate question id: " + id);
			}
			String category = requiredText(node, "category");
			String question = requiredText(node, "question");
			boolean isAnswerable = node.path("answerable").asBoolean();
			List<RequiredFact> facts = new ArrayList<>();
			for (JsonNode factNode : node.path("requiredFacts")) {
				String factId = requiredText(factNode, "id");
				List<SupportRange> alternatives = new ArrayList<>();
				for (JsonNode supportNode : factNode.path("alternatives")) {
					String documentId = requiredText(supportNode, "documentId");
					int start = supportNode.path("startOffset").asInt(-1);
					int end = supportNode.path("endOffset").asInt(-1);
					String quote = requiredText(supportNode, "quote");
					Document document = documents.get(documentId);
					if (document == null) {
						throw new IllegalArgumentException("Unknown support document: " + documentId);
					}
					String actual = codePointSubstring(document.text(), start, end);
					if (!actual.equals(quote)) {
						throw new IllegalArgumentException(
								"Gold range does not match quote: " + id + "/" + factId + "/" + documentId);
					}
					alternatives.add(new SupportRange(documentId, start, end, quote));
				}
				if (alternatives.isEmpty()) {
					throw new IllegalArgumentException("Fact has no support alternatives: " + id);
				}
				facts.add(new RequiredFact(factId, alternatives));
			}
			if (isAnswerable) {
				answerable++;
				if (facts.isEmpty()) {
					throw new IllegalArgumentException("Answerable question has no facts: " + id);
				}
			}
			else {
				noAnswer++;
				if (!facts.isEmpty()) {
					throw new IllegalArgumentException("No-answer question has Gold facts: " + id);
				}
			}
			questions.add(new Question(id, category, question, isAnswerable,
					List.copyOf(facts)));
		}
		if (questions.size() != 24 || answerable != 18 || noAnswer != 6) {
			throw new IllegalArgumentException(
					"Frozen calibration must contain 24 questions: 18 answerable and 6 no-answer");
		}
		return List.copyOf(questions);
	}

	private static StudyRules parseRules(JsonNode rules) {
		JsonNode chunking = rules.path("chunking");
		int target = chunking.path("targetCodePoints").asInt();
		int max = chunking.path("maxCodePoints").asInt();
		int overlap = chunking.path("overlapCodePoints").asInt();
		double k1 = rules.path("bm25").path("k1").asDouble();
		double b = rules.path("bm25").path("b").asDouble();
		int rrfK = rules.path("rrf").path("k").asInt();
		double denseWeight = rules.path("rrf").path("weights").path("dense").asDouble();
		double sparseWeight = rules.path("rrf").path("weights").path("sparse").asDouble();
		int denseDimensions = rules.path("syntheticDense").path("dimensions").asInt();
		List<StudyConfig> configs = new ArrayList<>();
		for (JsonNode node : rules.path("configs")) {
			configs.add(new StudyConfig(
					requiredText(node, "id"),
					requiredText(node, "kind"),
					node.has("sparse") ? node.path("sparse").asText() : "",
					node.path("candidateDepth").asInt(),
					node.path("finalTopK").asInt()));
		}
		long hybridCount = configs.stream().filter(config -> "hybrid".equals(config.kind())).count();
		int maxHybrid = rules.path("searchBudget").path("maxHybridConfigs").asInt();
		if (hybridCount > maxHybrid) {
			throw new IllegalArgumentException("Hybrid configuration budget exceeded");
		}
		if (configs.stream().anyMatch(config -> config.finalTopK() != 5)) {
			throw new IllegalArgumentException("Final Top-K must remain 5");
		}
		return new StudyRules(target, max, overlap, k1, b, rrfK, denseWeight, sparseWeight,
				denseDimensions, List.copyOf(configs));
	}

	private static ChunkedCorpus chunk(Map<String, Document> documents, StudyRules rules) {
		KnowledgeChunker chunker = new KnowledgeChunker(rules.targetCodePoints(),
				rules.maxCodePoints(), rules.overlapCodePoints());
		List<ResearchChunk> corpus = new ArrayList<>();
		List<DocumentChunks> documentsWithChunks = new ArrayList<>();
		for (Document document : documents.values()) {
			List<KnowledgeChunk> chunks = chunker.chunk(document.text());
			List<ResearchChunk> documentChunks = new ArrayList<>();
			for (KnowledgeChunk chunk : chunks) {
				ResearchChunk researchChunk = new ResearchChunk(
						new ChunkId(document.id(), chunk.startOffset(), chunk.endOffset()),
						chunk.text());
				documentChunks.add(researchChunk);
				corpus.add(researchChunk);
			}
			documentsWithChunks.add(new DocumentChunks(document, List.copyOf(documentChunks)));
		}
		return new ChunkedCorpus(List.copyOf(corpus), List.copyOf(documentsWithChunks));
	}

	private static QueryScores scoreQuery(List<ResearchChunk> corpus, String query,
			StudyRules rules) {
		int depth = rules.configs().stream()
			.mapToInt(StudyConfig::candidateDepth)
			.max()
			.orElse(20);
		return new QueryScores(
				AdvancedRagScoring.syntheticDense(corpus, query, rules.denseDimensions(), depth),
				AdvancedRagScoring.simpleLexical(corpus, query, depth),
				AdvancedRagScoring.bm25(corpus, query, rules.bm25K1(), rules.bm25B(), depth));
	}

	private static Outcome execute(StudyConfig config, QueryScores scores,
			List<ResearchChunk> corpus, List<RequiredFact> requiredFacts, StudyRules rules) {
		List<ScoredChunk> densePool = take(scores.dense(), config.candidateDepth());
		List<ScoredChunk> sparseSource = switch (config.sparse()) {
			case "simple" -> scores.simple();
			case "bm25" -> scores.bm25();
			default -> List.of();
		};
		List<ScoredChunk> sparsePool = take(sparseSource, config.candidateDepth());
		List<ScoredChunk> finalScoring;
		List<RankedItem> finalRanking;
		List<ScoredChunk> candidatePool;
		if ("dense".equals(config.kind())) {
			candidatePool = densePool;
			finalScoring = take(densePool, config.finalTopK());
			finalRanking = denseRanking(finalScoring, scores.dense());
		}
		else if ("sparse".equals(config.kind())) {
			finalScoring = sparsePool;
			candidatePool = finalScoring;
			finalRanking = sparseRanking(finalScoring, sparseSource);
		}
		else if ("hybrid".equals(config.kind())) {
			List<ScoredChunk> fused = AdvancedRagScoring.reciprocalRankFusion(
					List.of(densePool, sparsePool),
					List.of(rules.denseWeight(), rules.sparseWeight()),
					rules.rrfK(),
					config.finalTopK());
			finalScoring = fused;
			List<ScoredChunk> union = new ArrayList<>(densePool);
			union.addAll(sparsePool);
			candidatePool = union;
			finalRanking = fusedRanking(fused, densePool, sparsePool,
					scores.dense(), sparseSource);
		}
		else {
			throw new IllegalArgumentException("Unknown configuration kind: " + config.kind());
		}
		List<ResearchChunk> poolChunks = candidatePool.stream().map(ScoredChunk::chunk).toList();
		List<ResearchChunk> finalChunks = finalScoring.stream().map(ScoredChunk::chunk).toList();
		Metrics metrics = null;
		Map<String, String> missReasons = new LinkedHashMap<>();
		if (!requiredFacts.isEmpty()) {
			metrics = AdvancedRagEvaluation.evaluate(corpus, poolChunks, finalChunks,
					requiredFacts);
			for (String factId : metrics.missedFactIds()) {
				RequiredFact fact = requiredFacts.stream()
					.filter(item -> item.id().equals(factId))
					.findFirst()
					.orElseThrow();
				String reason;
				if (!AdvancedRagEvaluation.anyChunkSupportsFact(corpus, fact)) {
					reason = "chunk_boundary_split_or_uncovered_gold";
				}
				else if (!AdvancedRagEvaluation.anyChunkSupportsFact(poolChunks, fact)) {
					reason = "candidate_miss";
				}
				else {
					reason = "candidate_to_context_loss";
				}
				missReasons.put(factId, reason);
			}
		}
		boolean sparseEmpty = sparseSource.isEmpty();
		return new Outcome(config, poolChunks, finalRanking, metrics, missReasons, sparseEmpty);
	}

	private static List<RankedItem> denseRanking(List<ScoredChunk> finalScoring,
			List<ScoredChunk> dense) {
		List<RankedItem> ranking = new ArrayList<>();
		for (ScoredChunk item : finalScoring) {
			ranking.add(new RankedItem(item.chunk(), item.score(), rankOf(dense, item.chunk().id()),
					null));
		}
		return List.copyOf(ranking);
	}

	private static List<RankedItem> sparseRanking(List<ScoredChunk> finalScoring,
			List<ScoredChunk> sparse) {
		List<RankedItem> ranking = new ArrayList<>();
		for (ScoredChunk item : finalScoring) {
			ranking.add(new RankedItem(item.chunk(), item.score(), null,
					rankOf(sparse, item.chunk().id())));
		}
		return List.copyOf(ranking);
	}

	private static List<RankedItem> fusedRanking(List<ScoredChunk> fused,
			List<ScoredChunk> densePool, List<ScoredChunk> sparsePool,
			List<ScoredChunk> dense, List<ScoredChunk> sparse) {
		List<RankedItem> ranking = new ArrayList<>();
		for (ScoredChunk item : fused) {
			Integer denseRank = rankOf(dense, item.chunk().id());
			Integer sparseRank = rankOf(sparse, item.chunk().id());
			ranking.add(new RankedItem(item.chunk(), item.score(),
					densePool.stream().anyMatch(candidate -> candidate.chunk().id().equals(item.chunk().id()))
							? denseRank : null,
					sparsePool.stream().anyMatch(candidate -> candidate.chunk().id().equals(item.chunk().id()))
							? sparseRank : null));
		}
		return List.copyOf(ranking);
	}

	private static Integer rankOf(List<ScoredChunk> ranking, ChunkId id) {
		for (int index = 0; index < ranking.size(); index++) {
			if (ranking.get(index).chunk().id().equals(id)) {
				return index + 1;
			}
		}
		return null;
	}

	private static List<ScoredChunk> take(List<ScoredChunk> source, int limit) {
		return List.copyOf(source.subList(0, Math.min(limit, source.size())));
	}

	private static ObjectNode chunkingReport(StudyRules rules, ChunkedCorpus chunked) {
		ObjectNode node = MAPPER.createObjectNode();
		node.put("reuse", "KnowledgeChunker");
		node.put("targetCodePoints", rules.targetCodePoints());
		node.put("maxCodePoints", rules.maxCodePoints());
		node.put("overlapCodePoints", rules.overlapCodePoints());
		node.put("documentCount", chunked.documents().size());
		node.put("chunkCount", chunked.corpus().size());
		int codePoints = 0;
		long bytes = 0;
		for (DocumentChunks document : chunked.documents()) {
			codePoints += codePointCount(document.document().text());
			bytes += document.document().text().getBytes(StandardCharsets.UTF_8).length;
		}
		node.put("sourceDocumentCodePoints", codePoints);
		node.put("sourceDocumentUtf8Bytes", bytes);
		return node;
	}

	private static ObjectNode historicalBoundary() {
		ObjectNode node = MAPPER.createObjectNode();
		node.put("f17Run2Source", "evidence/f17-final-v2/F-17-final-v2-run2.json");
		node.put("f17Run2RecordedRetrievalCandidatesPerQuestion", 5);
		node.put("fullPoolReplay", "NOT_RUN");
		node.put("reason",
				"Recorded F-17 rows contain only Top-5 candidates; full collection and BM25 DF/N/avgdl cannot be reconstructed");
		node.put("exp07Role", "Reference baseline contract only; not blended with the new frozen calibration");
		return node;
	}

	private static ArrayNode configSummaries(StudyRules rules,
			Map<String, Aggregate> aggregates) {
		ArrayNode array = MAPPER.createArrayNode();
		for (StudyConfig config : rules.configs()) {
			Aggregate aggregate = aggregates.get(config.id());
			ObjectNode node = array.addObject();
			node.put("id", config.id());
			node.put("kind", config.kind());
			if (!config.sparse().isEmpty()) {
				node.put("sparse", config.sparse());
			}
			node.put("candidateDepth", config.candidateDepth());
			node.put("finalTopK", config.finalTopK());
			ObjectNode metrics = node.putObject("metrics");
			metrics.put("answerableQuestions", aggregate.answerableQuestions);
			metrics.put("noAnswerQuestions", aggregate.noAnswerQuestions);
			metrics.put("requiredFacts", aggregate.requiredFacts);
			metrics.put("coveredFacts", aggregate.coveredFacts);
			metrics.put("factRecallMicro", ratio(aggregate.coveredFacts, aggregate.requiredFacts));
			metrics.put("factRecallMacro", ratio(aggregate.factRecallSum,
					aggregate.answerableQuestions));
			metrics.put("allEvidence", aggregate.allEvidence);
			metrics.put("allEvidenceRate",
					ratio(aggregate.allEvidence, aggregate.answerableQuestions));
			metrics.put("documentAnyHit", aggregate.documentAnyHit);
			metrics.put("documentAnyHitRate",
					ratio(aggregate.documentAnyHit, aggregate.answerableQuestions));
			metrics.put("documentMrrAt5",
					ratio(aggregate.documentMrrSum, aggregate.answerableQuestions));
			metrics.put("ndcgAt5", ratio(aggregate.ndcgSum, aggregate.answerableQuestions));
			metrics.put("candidatePoolCoveredFacts", aggregate.poolCoveredFacts);
			metrics.put("candidateToContextLossFacts", aggregate.lossFacts);
			metrics.put("candidateToContextLossRate",
					ratio(aggregate.lossFacts, aggregate.requiredFacts));
			metrics.put("questionsWithCandidateToContextLoss",
					aggregate.questionsWithLoss);
			metrics.put("noAnswerFinalEmpty", aggregate.noAnswerFinalEmpty);
			metrics.put("noAnswerActualRefusal", "NOT_RUN_NO_MODEL");
			ObjectNode failures = metrics.putObject("failureCounts");
			aggregate.failureCounts.forEach(failures::put);
		}
		return array;
	}

	private static ArrayNode questionResults(List<Question> questions, StudyRules rules,
			Map<String, Map<String, Outcome>> outcomesByQuestion,
			List<ResearchChunk> corpus) {
		ArrayNode array = MAPPER.createArrayNode();
		for (Question question : questions) {
			ObjectNode node = array.addObject();
			node.put("id", question.id());
			node.put("category", question.category());
			node.put("question", question.question());
			node.put("answerable", question.answerable());
			ArrayNode facts = node.putArray("requiredFacts");
			for (RequiredFact fact : question.requiredFacts()) {
				ObjectNode factNode = facts.addObject();
				factNode.put("id", fact.id());
				factNode.put("singleChunkCoverable",
						AdvancedRagEvaluation.anyChunkSupportsFact(corpus, fact));
				ArrayNode alternatives = factNode.putArray("alternatives");
				for (SupportRange support : fact.alternatives()) {
					ObjectNode supportNode = alternatives.addObject();
					supportNode.put("documentId", support.documentId());
					supportNode.put("startOffset", support.startOffset());
					supportNode.put("endOffset", support.endOffset());
				}
			}
			ArrayNode configs = node.putArray("configs");
			for (StudyConfig config : rules.configs()) {
				Outcome outcome = outcomesByQuestion.get(question.id()).get(config.id());
				ObjectNode configNode = configs.addObject();
				configNode.put("id", config.id());
				configNode.put("candidatePoolSize", outcome.candidatePool().size());
				configNode.put("finalSize", outcome.finalRanking().size());
				configNode.put("sparseEmpty", outcome.sparseEmpty());
				ArrayNode ranking = configNode.putArray("finalRanking");
				for (int index = 0; index < outcome.finalRanking().size(); index++) {
					RankedItem item = outcome.finalRanking().get(index);
					ObjectNode rankNode = ranking.addObject();
					rankNode.put("rank", index + 1);
					rankNode.put("chunkId", chunkLabel(item.chunk().id()));
					rankNode.put("score", item.score());
					if (item.denseRank() != null) {
						rankNode.put("denseRank", item.denseRank());
					}
					if (item.sparseRank() != null) {
						rankNode.put("sparseRank", item.sparseRank());
					}
					ArrayNode coveredFacts = rankNode.putArray("coveredFacts");
					for (RequiredFact fact : question.requiredFacts()) {
						if (AdvancedRagEvaluation.chunkSupportsFact(item.chunk(), fact)) {
							coveredFacts.add(fact.id());
						}
					}
				}
				if (outcome.metrics() != null) {
					Metrics metrics = outcome.metrics();
					ObjectNode metricNode = configNode.putObject("metrics");
					metricNode.put("documentAnyHit", metrics.documentAnyHit());
					metricNode.put("documentMrr", metrics.documentMrr());
					metricNode.put("requiredFacts", metrics.requiredFacts());
					metricNode.put("coveredFacts", metrics.coveredFacts());
					metricNode.put("factRecall", metrics.factRecall());
					metricNode.put("factAllEvidence", metrics.factAllEvidence());
					metricNode.put("ndcgAt5", metrics.ndcg());
					metricNode.put("candidatePoolCoveredFacts", metrics.poolCoveredFacts());
					metricNode.put("candidateToContextLoss",
							metrics.candidateToContextLoss());
					ArrayNode covered = metricNode.putArray("coveredFactIds");
					metrics.coveredFactIds().forEach(covered::add);
					ArrayNode missed = metricNode.putArray("missedFactIds");
					metrics.missedFactIds().forEach(missed::add);
					ArrayNode lost = metricNode.putArray("lostFactIds");
					metrics.lostFactIds().forEach(lost::add);
					ObjectNode reasons = configNode.putObject("missReasons");
					outcome.missReasons().forEach(reasons::put);
				}
				else {
					configNode.put("retrievalMetrics", "NOT_APPLICABLE_NO_GOLD");
					configNode.put("actualRefusal", "NOT_RUN_NO_MODEL");
				}
			}
		}
		return array;
	}

	private static ArrayNode comparisons(StudyRules rules, List<Question> questions,
			Map<String, Map<String, Outcome>> outcomesByQuestion) {
		String baselineId = "AR-EXP-00-dense-top5";
		ArrayNode comparisons = MAPPER.createArrayNode();
		for (StudyConfig config : rules.configs()) {
			if (config.id().equals(baselineId)) {
				continue;
			}
			int gainedAllEvidence = 0;
			int lostAllEvidence = 0;
			int newlyCoveredFacts = 0;
			int lostCoveredFacts = 0;
			ArrayNode gainedIds = MAPPER.createArrayNode();
			ArrayNode lostIds = MAPPER.createArrayNode();
			for (Question question : questions) {
				if (!question.answerable()) {
					continue;
				}
				Metrics baseline = outcomesByQuestion.get(question.id()).get(baselineId).metrics();
				Metrics current = outcomesByQuestion.get(question.id()).get(config.id()).metrics();
				if (!baseline.factAllEvidence() && current.factAllEvidence()) {
					gainedAllEvidence++;
					gainedIds.add(question.id());
				}
				if (baseline.factAllEvidence() && !current.factAllEvidence()) {
					lostAllEvidence++;
					lostIds.add(question.id());
				}
				newlyCoveredFacts += difference(current.coveredFactIds(),
						baseline.coveredFactIds()).size();
				lostCoveredFacts += difference(baseline.coveredFactIds(),
						current.coveredFactIds()).size();
			}
			ObjectNode node = comparisons.addObject();
			node.put("baseline", baselineId);
			node.put("candidate", config.id());
			node.put("allEvidenceGainedQuestions", gainedAllEvidence);
			node.put("allEvidenceLostQuestions", lostAllEvidence);
			node.put("newlyCoveredFacts", newlyCoveredFacts);
			node.put("newlyLostFacts", lostCoveredFacts);
			node.set("allEvidenceGainedQuestionIds", gainedIds);
			node.set("allEvidenceLostQuestionIds", lostIds);
		}
		return comparisons;
	}

	private static ObjectNode notRun() {
		ObjectNode node = MAPPER.createObjectNode();
		node.put("realLocalEmbedding", "NOT_RUN_NO_MODEL_AUTHORIZATION");
		node.put("productionPostgresqlSql", "NOT_RUN_NO_SERVICE_PERMISSION");
		node.put("independentHoldout", "NOT_RUN_SEALED_NOT_READ");
		node.put("generationAndRefusalSemantics", "NOT_RUN_NO_MODEL");
		node.put("realHostLatencyMemorySwap", "NOT_RUN_NO_LOCAL_MODEL");
		node.put("historicalTop5FullPoolReplay",
				"NOT_RUN_FULL_COLLECTION_AND_BM25_STATISTICS_ABSENT");
		node.put("f19Implementation", "NOT_AUTHORIZED");
		return node;
	}

	private static ObjectNode checkpointBRequest(ChunkedCorpus chunked,
			List<Question> questions, StudyRules rules, String datasetSha256) {
		ObjectNode request = MAPPER.createObjectNode();
		request.put("authorizationStatus", "NOT_GRANTED_THIS_CHECKPOINT");
		request.put("datasetSha256", datasetSha256);
		request.put("model", "qwen3-embedding:0.6b");
		request.put("modelDigest",
				"ac6da0dfba84a81fdbfbaf330198c33cd77c4cdfc53e8bc50eb581914a15621d");
		request.put("dimensions", 1024);
		request.put("batchSize", 4);
		request.put("documentCount", chunked.documents().size());
		request.put("chunkCount", chunked.corpus().size());
		int ingestionCalls = 0;
		int chunkCodePoints = 0;
		long chunkUtf8Bytes = 0;
		int maxChunkCodePoints = 0;
		ArrayNode documents = request.putArray("documents");
		for (DocumentChunks document : chunked.documents()) {
			int chunks = document.chunks().size();
			int batches = (chunks + 3) / 4;
			ingestionCalls += batches;
			ObjectNode node = documents.addObject();
			node.put("documentId", document.document().id());
			node.put("chunkCount", chunks);
			node.put("embeddingBatches", batches);
			int documentCodePoints = 0;
			long documentBytes = 0;
			for (ResearchChunk chunk : document.chunks()) {
				int codePoints = codePointCount(chunk.text());
				int bytes = chunk.text().getBytes(StandardCharsets.UTF_8).length;
				chunkCodePoints += codePoints;
				chunkUtf8Bytes += bytes;
				documentCodePoints += codePoints;
				documentBytes += bytes;
				maxChunkCodePoints = Math.max(maxChunkCodePoints, codePoints);
			}
			node.put("chunkContentCodePoints", documentCodePoints);
			node.put("chunkContentUtf8Bytes", documentBytes);
		}
		int queryCalls = questions.size();
		int queryCodePoints = 0;
		long queryUtf8Bytes = 0;
		int maxQueryCodePoints = 0;
		for (Question question : questions) {
			int codePoints = codePointCount(question.question());
			queryCodePoints += codePoints;
			queryUtf8Bytes += question.question().getBytes(StandardCharsets.UTF_8).length;
			maxQueryCodePoints = Math.max(maxQueryCodePoints, codePoints);
		}
		Question verificationQuery = questions.getFirst();
		int verificationCodePoints = codePointCount(verificationQuery.question());
		long verificationUtf8Bytes = verificationQuery.question()
			.getBytes(StandardCharsets.UTF_8).length;
		int verificationCalls = 2;
		int totalCalls = ingestionCalls + queryCalls + verificationCalls;
		ObjectNode calls = request.putObject("maxPhysicalApiEmbedCalls");
		calls.put("documentIngestion", ingestionCalls);
		calls.put("calibrationQueries", queryCalls);
		calls.put("coldHotVerification", verificationCalls);
		calls.put("total", totalCalls);
		request.put("queryEmbeddingReuse",
				"Each unique calibration query is embedded once and reused across all offline strategy replays");
		ObjectNode input = request.putObject("maxInputContent");
		input.put("totalCodePoints",
				chunkCodePoints + queryCodePoints + verificationCodePoints * verificationCalls);
		input.put("totalUtf8Bytes",
				chunkUtf8Bytes + queryUtf8Bytes + verificationUtf8Bytes * verificationCalls);
		input.put("maxChunkCodePoints", maxChunkCodePoints);
		input.put("maxQueryCodePoints", maxQueryCodePoints);
		ObjectNode verification = request.putObject("coldHotVerification");
		verification.put("queryId", verificationQuery.id());
		verification.put("calls", verificationCalls);
		verification.put("purpose",
				"One cold-model query probe and one immediate hot-model query probe; no extra parameter grid queries");
		ObjectNode deadline = request.putObject("deadlines");
		deadline.put("queryTimeoutSeconds", 30);
		deadline.put("documentIngestionSeconds", 120);
		deadline.put("totalRunSeconds", 1200);
		deadline.put("noRetry", true);
		ObjectNode isolation = request.putObject("isolationPlan");
		isolation.put("composeProject", "isolated synthetic calibration only");
		isolation.put("modelPreparedBeforeRun", true);
		isolation.put("downloadsAllowed", false);
		isolation.put("liveKeyOrGrant", "ABSENT");
		isolation.put("generationModel", "NOT_STARTED");
		isolation.put("externalModelEgress", "DENIED");
		isolation.put("hostGpu", false);
		isolation.put("singleInferenceSlot", true);
		isolation.put("stopCondition", "STOP on missing model, isolation failure, identity mismatch, or uncertain request");
		request.put("finalTopK", rules.configs().stream()
			.mapToInt(StudyConfig::finalTopK)
			.max()
			.orElse(5));
		return request;
	}

	private static String codePointSubstring(String text, int start, int end) {
		int total = codePointCount(text);
		if (start < 0 || end < start || end > total) {
			throw new IllegalArgumentException(
					"Gold range outside document: [" + start + "," + end + ") of " + total);
		}
		int startIndex = text.offsetByCodePoints(0, start);
		int endIndex = text.offsetByCodePoints(startIndex, end - start);
		return text.substring(startIndex, endIndex);
	}

	private static int codePointCount(String text) {
		return text.codePointCount(0, text.length());
	}

	private static String chunkLabel(ChunkId id) {
		return id.documentId() + ":" + id.startOffset() + "-" + id.endOffset();
	}

	private static Set<String> difference(Set<String> left, Set<String> right) {
		Set<String> result = new LinkedHashSet<>(left);
		result.removeAll(right);
		return result;
	}

	private static double ratio(double numerator, double denominator) {
		return denominator == 0 ? 0 : numerator / denominator;
	}

	private static String requiredText(JsonNode node, String field) {
		String value = node.path(field).asText();
		if (value == null || value.isBlank()) {
			throw new IllegalArgumentException("Missing required field: " + field);
		}
		return value;
	}

	private static ResourceFile resource(String path) throws IOException {
		try (InputStream input = AdvancedRagOfflineStudy.class.getResourceAsStream(path)) {
			if (input == null) {
				throw new IllegalStateException("Missing research resource: " + path);
			}
			byte[] bytes = input.readAllBytes();
			return new ResourceFile(bytes, sha256(bytes));
		}
	}

	private static String sha256(byte[] bytes) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
		}
		catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException("SHA-256 is unavailable", exception);
		}
	}

	private record ResourceFile(byte[] bytes, String sha256) {
	}

	private record Document(String id, String filename, String text, String textSha256) {
	}

	private record Question(String id, String category, String question, boolean answerable,
			List<RequiredFact> requiredFacts) {
	}

	private record StudyConfig(String id, String kind, String sparse, int candidateDepth,
			int finalTopK) {
	}

	private record StudyRules(int targetCodePoints, int maxCodePoints, int overlapCodePoints,
			double bm25K1, double bm25B, int rrfK, double denseWeight, double sparseWeight,
			int denseDimensions, List<StudyConfig> configs) {
	}

	private record ChunkedCorpus(List<ResearchChunk> corpus,
			List<DocumentChunks> documents) {
	}

	private record DocumentChunks(Document document, List<ResearchChunk> chunks) {
	}

	private record QueryScores(List<ScoredChunk> dense, List<ScoredChunk> simple,
			List<ScoredChunk> bm25) {
	}

	private record RankedItem(ResearchChunk chunk, double score, Integer denseRank,
			Integer sparseRank) {
	}

	private record Outcome(StudyConfig config, List<ResearchChunk> candidatePool,
			List<RankedItem> finalRanking, Metrics metrics, Map<String, String> missReasons,
			boolean sparseEmpty) {
	}

	private static final class Aggregate {

		private int answerableQuestions;
		private int noAnswerQuestions;
		private int requiredFacts;
		private int coveredFacts;
		private double factRecallSum;
		private int allEvidence;
		private int documentAnyHit;
		private double documentMrrSum;
		private double ndcgSum;
		private int poolCoveredFacts;
		private int lossFacts;
		private int questionsWithLoss;
		private int noAnswerFinalEmpty;
		private final Map<String, Integer> failureCounts = new LinkedHashMap<>();

		private void add(Question question, Outcome outcome) {
			if (!question.answerable()) {
				noAnswerQuestions++;
				if (outcome.finalRanking().isEmpty()) {
					noAnswerFinalEmpty++;
				}
				return;
			}
			answerableQuestions++;
			Metrics metrics = outcome.metrics();
			requiredFacts += metrics.requiredFacts();
			coveredFacts += metrics.coveredFacts();
			factRecallSum += metrics.factRecall();
			if (metrics.factAllEvidence()) {
				allEvidence++;
			}
			if (metrics.documentAnyHit()) {
				documentAnyHit++;
			}
			documentMrrSum += metrics.documentMrr();
			ndcgSum += metrics.ndcg();
			poolCoveredFacts += metrics.poolCoveredFacts();
			lossFacts += metrics.candidateToContextLoss();
			if (metrics.candidateToContextLoss() > 0) {
				questionsWithLoss++;
			}
			for (String reason : outcome.missReasons().values()) {
				failureCounts.merge(reason, 1, Integer::sum);
			}
		}
	}
}
