package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import dev.ragent.next.knowledge.AdvancedRagEvaluation.RequiredFact;
import dev.ragent.next.knowledge.AdvancedRagEvaluation.SupportRange;
import dev.ragent.next.knowledge.AdvancedRagScoring.ChunkId;
import dev.ragent.next.knowledge.AdvancedRagScoring.ResearchChunk;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class AdvancedRagSelectionOfflineTests {

	private static final ObjectMapper MAPPER = new ObjectMapper();
	private static final String ROOT = "/rag/research/f18/selection-v1/";
	private static final String DATASET = ROOT + "selection-dataset-v1.json";
	private static final String MANIFEST = ROOT + "selection-manifest.json";
	private static final String RULES = ROOT + "selection-rules-candidate.md";
	private static final String DETAILS = ROOT + "static-validation-details.json";
	private static final String REVIEW_NOTES = ROOT + "offline-review-notes-v1.json";
	private static final String DATASET_SHA256 =
			"2f5be3a57d0a5e9804086152e6dcccac53ee21cd0753dbebfd444bdd42d26ad1";
	private static final String MANIFEST_SHA256 =
			"91ce8b7d727c416fa27da7fb71aa4b36321c0f9b0e39b2397a65e52e9f1fb11c";
	private static final String RULES_SHA256 =
			"7c0e0766302a70bd04e9cb4f09285db629afd9c440b4e6d3944e8d3e3d4d67de";
	private static final String DETAILS_SHA256 =
			"0404b38393e09d8744f0020dbb6a2fe842b380c41b4e2d4bd99be220cd8d146d";

	@Test
	void originalInputsStaySeparateAndBindDocumentsQuestionsAndGold() throws Exception {
		Fixture fixture = fixture();

		assertThat(fixture.dataset().sha256()).isEqualTo(DATASET_SHA256);
		assertThat(fixture.manifest().sha256()).isEqualTo(MANIFEST_SHA256);
		assertThat(fixture.rules().sha256()).isEqualTo(RULES_SHA256);
		assertThat(fixture.details().sha256()).isEqualTo(DETAILS_SHA256);
		assertThat(fixture.datasetJson().path("schemaVersion").asInt()).isEqualTo(1);
		assertThat(fixture.datasetJson().path("datasetId").asText())
			.isEqualTo("f18-business-selection-v1");
		assertThat(fixture.datasetJson().path("status").asText())
			.isEqualTo("DESIGN_CANDIDATE_NOT_FROZEN");
		assertThat(fixture.manifestJson().path("datasetSha256").asText())
			.isEqualTo(DATASET_SHA256);
		assertThat(fixture.manifestJson().path("status").asText())
			.isEqualTo("DESIGN_CANDIDATE_NOT_FROZEN");

		assertThat(fixture.documents()).hasSize(30);
		assertThat(fixture.documents().values()
			.stream()
			.map(DocumentFile::filename)
			.collect(Collectors.toSet())).hasSize(30);
		assertThat(fixture.documents().values())
			.allSatisfy(document -> {
				assertThat(document.filename()).endsWith(".md");
				ResourceFile markdown = resource(
						ROOT + "documents/" + document.filename());
				assertThat(markdown.bytes())
					.isEqualTo(document.text().getBytes(StandardCharsets.UTF_8));
				assertThat(markdown.sha256()).isEqualTo(document.textSha256());
				KnowledgeFilePolicy.ValidatedFile validated =
						KnowledgeFilePolicy.validate(document.filename(), markdown.bytes());
				assertThat(validated.text()).isEqualTo(document.text());
				assertThat(validated.sha256()).isEqualTo(document.textSha256());
			});

		assertThat(fixture.questions()).hasSize(40);
		assertThat(fixture.questions().stream().filter(Question::answerable).count())
			.isEqualTo(32);
		assertThat(fixture.questions().stream().filter(question -> !question.answerable()).count())
			.isEqualTo(8);
		List<Fact> facts = fixture.questions()
			.stream()
			.filter(Question::answerable)
			.flatMap(question -> question.facts().stream())
			.toList();
		assertThat(facts).hasSize(68);
		assertThat(facts.stream().filter(Fact::critical).count()).isEqualTo(17);
		assertThat(facts.stream().mapToInt(fact -> fact.alternatives().size()).sum())
			.isEqualTo(75);
		assertThat(fixture.questions())
			.filteredOn(question -> !question.answerable())
			.allSatisfy(question -> {
				assertThat(question.facts()).isEmpty();
				assertThat(question.unanswerableReason()).isNotBlank();
				assertThat(question.groundTruth()).isNotBlank();
			});

		assertThat(counts(fixture.questions(), Question::category))
			.containsEntry("basic", 6L)
			.containsEntry("exact_entity", 6L)
			.containsEntry("semantic_cross_language", 5L)
			.containsEntry("cross_document", 6L)
			.containsEntry("policy_version", 5L)
			.containsEntry("long_duplicate", 4L)
			.containsEntry("unanswerable", 8L);
		assertThat(counts(fixture.questions(), Question::difficulty))
			.containsEntry("easy", 7L)
			.containsEntry("medium", 21L)
			.containsEntry("hard", 12L);
		assertThat(counts(fixture.questions(), Question::language))
			.containsEntry("zh", 24L)
			.containsEntry("en", 16L);

		JsonNode review = MAPPER.readTree(resource(REVIEW_NOTES).bytes());
		assertThat(review.path("reviewedDatasetSha256").asText())
			.isEqualTo(DATASET_SHA256);
		assertThat(review.path("changesToDataset").asBoolean()).isFalse();
		assertThat(review.path("findings")).hasSize(1);
		assertThat(review.path("findings").get(0).path("questionId").asText())
			.isEqualTo("s37");
		assertThat(review.path("findings").get(0).path("kind").asText())
			.isEqualTo("unanswerable_boundary");
	}

	@Test
	void currentChunkerReproducesAll46ChunksAndContainsEveryGoldInterval() throws Exception {
		Fixture fixture = fixture();
		Map<String, List<KnowledgeChunk>> chunksByDocument =
				chunkDocuments(fixture.documents());

		assertThat(chunksByDocument.values().stream().mapToInt(List::size).sum()).isEqualTo(46);
		assertThat(chunksByDocument.values().stream().flatMap(List::stream))
			.allSatisfy(chunk -> assertThat(chunk.endOffset() - chunk.startOffset())
				.isLessThanOrEqualTo(799));

		List<String> actualIntervals = chunksByDocument.entrySet()
			.stream()
			.flatMap(entry -> entry.getValue()
				.stream()
				.map(chunk -> chunkId(entry.getKey(), chunk)))
			.toList();
		List<String> declaredIntervals = new ArrayList<>();
		for (JsonNode node : fixture.detailsJson().path("chunkIntervals")) {
			declaredIntervals.add(node.path("chunkId").asText());
		}
		assertThat(actualIntervals)
			.containsExactlyInAnyOrderElementsOf(declaredIntervals);

		Map<String, JsonNode> manifestDocuments = new LinkedHashMap<>();
		for (JsonNode node : fixture.manifestJson().path("chunker").path("perDocument")) {
			manifestDocuments.put(node.path("id").asText(), node);
		}
		assertThat(manifestDocuments.keySet())
			.containsExactlyInAnyOrderElementsOf(fixture.documents().keySet());
		for (DocumentFile document : fixture.documents().values()) {
			List<KnowledgeChunk> chunks = chunksByDocument.get(document.id());
			JsonNode declared = manifestDocuments.get(document.id());
			assertThat(chunks).isNotEmpty();
			assertThat(declared.path("textSha256").asText())
				.isEqualTo(document.textSha256());
			assertThat(declared.path("codePoints").asInt())
				.isEqualTo(codePoints(document.text()));
			assertThat(declared.path("utf8Bytes").asInt())
				.isEqualTo(document.text().getBytes(StandardCharsets.UTF_8).length);
			assertThat(declared.path("chunks").asInt()).isEqualTo(chunks.size());
			assertThat(declared.path("batches").asInt())
				.isEqualTo(ceilDiv(chunks.size(), 4));
			for (KnowledgeChunk chunk : chunks) {
				assertThat(codePointSubstring(document.text(), chunk.startOffset(),
						chunk.endOffset())).isEqualTo(chunk.text());
			}
		}

		for (Question question : fixture.questions()) {
			for (Fact fact : question.facts()) {
				boolean singleChunkCoverable = fact.alternatives()
					.stream()
					.anyMatch(support -> chunksByDocument.get(support.documentId())
						.stream()
						.anyMatch(chunk -> contains(chunk, support)));
				assertThat(fact.singleChunkCoverable()).isEqualTo(singleChunkCoverable);
				assertThat(singleChunkCoverable).isTrue();
			}
		}
	}

	@Test
	void existingEvaluatorCoversAllAnswerableQuestionsWithAFixedTopFiveWitness()
			throws Exception {
		Fixture fixture = fixture();
		Map<String, List<KnowledgeChunk>> chunksByDocument =
				chunkDocuments(fixture.documents());
		List<ResearchChunk> corpus = researchChunks(chunksByDocument);
		Map<String, ResearchChunk> chunksById = corpus.stream()
			.collect(Collectors.toMap(chunk -> chunkKey(chunk.id()), Function.identity()));
		Map<String, JsonNode> declared = new LinkedHashMap<>();
		for (JsonNode node : fixture.detailsJson().path("questions")) {
			declared.put(node.path("questionId").asText(), node);
		}

		Map<Integer, Long> minimumSizes = new LinkedHashMap<>();
		int answerable = 0;
		for (Question question : fixture.questions()) {
			JsonNode details = declared.get(question.id());
			assertThat(details).isNotNull();
			assertThat(details.path("answerable").asBoolean())
				.isEqualTo(question.answerable());
			assertThat(details.path("requiredFactCount").asInt())
				.isEqualTo(question.facts().size());
			if (!question.answerable()) {
				assertThat(details.path("minimumCoverChunks").asInt()).isZero();
				continue;
			}
			answerable++;
			List<RequiredFact> requiredFacts = evaluationFacts(question);
			List<ResearchChunk> witness = minimumWitness(corpus, requiredFacts, 5);
			assertThat(witness).isNotNull();
			assertThat(details.path("minimumCoverChunks").asInt()).isEqualTo(witness.size());
			minimumSizes.merge(witness.size(), 1L, Long::sum);

			AdvancedRagEvaluation.Metrics metrics =
					AdvancedRagEvaluation.evaluate(corpus, corpus, witness, requiredFacts);
			assertThat(metrics.factAllEvidence()).isTrue();
			assertThat(metrics.coveredFacts()).isEqualTo(requiredFacts.size());
			assertThat(metrics.candidateToContextLoss()).isZero();

			List<String> example = new ArrayList<>();
			for (JsonNode node : details.path("exampleMinimumCover")) {
				example.add(node.asText());
			}
			assertThat(example).hasSize(witness.size());
			List<ResearchChunk> exampleChunks = example.stream()
				.map(chunksById::get)
				.toList();
			assertThat(exampleChunks).doesNotContainNull();
			assertThat(AdvancedRagEvaluation.coveredFactIds(exampleChunks, requiredFacts))
				.hasSize(requiredFacts.size());

			for (Fact fact : question.facts()) {
				Set<String> actualSupportingChunks = corpus.stream()
					.filter(chunk -> AdvancedRagEvaluation.chunkSupportsFact(chunk,
							new RequiredFact(fact.id(), fact.alternatives()
								.stream()
								.map(AdvancedRagSelectionOfflineTests::supportRange)
								.toList())))
					.map(chunk -> chunkKey(chunk.id()))
					.collect(Collectors.toCollection(LinkedHashSet::new));
				Set<String> declaredSupportingChunks = textSet(
						details.path("supportingChunks").path(fact.id()));
				assertThat(actualSupportingChunks)
					.containsExactlyInAnyOrderElementsOf(declaredSupportingChunks);
			}
		}
		assertThat(answerable).isEqualTo(32);
		assertThat(minimumSizes)
			.containsExactlyInAnyOrderEntriesOf(Map.of(1, 21L, 2, 10L, 3, 1L));
	}

	@Test
	void candidateEmbeddingBudgetMatchesCurrentBatchAndRawInputContracts() throws Exception {
		Fixture fixture = fixture();
		Map<String, List<KnowledgeChunk>> chunksByDocument =
				chunkDocuments(fixture.documents());

		int ingestionRequests = chunksByDocument.values()
			.stream()
			.mapToInt(chunks -> ceilDiv(chunks.size(), 4))
			.sum();
		List<String> normalizedQueries = fixture.questions()
			.stream()
			.map(question -> question.question().strip())
			.toList();
		String probeQuery = fixture.questions()
			.stream()
			.filter(question -> "s01".equals(question.id()))
			.findFirst()
			.orElseThrow()
			.question()
			.strip();
		List<String> inputs = new ArrayList<>();
		chunksByDocument.values().stream().flatMap(List::stream)
			.forEach(chunk -> inputs.add(chunk.text()));
		inputs.addAll(normalizedQueries);
		inputs.add(probeQuery);
		inputs.add(probeQuery);

		assertThat(ingestionRequests).isEqualTo(30);
		assertThat(normalizedQueries).hasSize(40);
		assertThat(ingestionRequests + normalizedQueries.size() + 2).isEqualTo(72);
		assertThat(inputs.stream().mapToInt(AdvancedRagSelectionOfflineTests::codePoints).sum())
			.isEqualTo(31166);
		assertThat(inputs.stream()
			.mapToInt(input -> input.getBytes(StandardCharsets.UTF_8).length)
			.sum()).isEqualTo(44426);
		assertThat(inputs.stream()
			.mapToInt(AdvancedRagSelectionOfflineTests::codePoints)
			.max()
			.orElseThrow()).isEqualTo(799);
		assertThat(normalizedQueries.stream()
			.mapToInt(AdvancedRagSelectionOfflineTests::codePoints)
			.max()
			.orElseThrow()).isEqualTo(181);

		JsonNode budget = fixture.manifestJson().path("candidateBudget");
		assertThat(budget.path("authorization").asText()).isEqualTo("NOT_GRANTED");
		assertThat(budget.path("batchSize").asInt()).isEqualTo(4);
		assertThat(budget.path("ingestionBatches").asInt()).isEqualTo(ingestionRequests);
		assertThat(budget.path("uniqueQueryEmbeds").asInt()).isEqualTo(40);
		assertThat(budget.path("extraProbes").asInt()).isEqualTo(2);
		assertThat(budget.path("maxEmbedRequests").asInt()).isEqualTo(72);
		assertThat(budget.path("maxTextCodePoints").asInt()).isEqualTo(31166);
		assertThat(budget.path("maxTextUtf8Bytes").asInt()).isEqualTo(44426);
	}

	@Test
	void proposedMatrixAndPromotionRulesRemainExplicitAndUnfrozen() throws Exception {
		Fixture fixture = fixture();
		List<String> matrixRows = new String(fixture.rules().bytes(),
				StandardCharsets.UTF_8).lines()
			.filter(line -> line.startsWith("| C-"))
			.toList();

		assertThat(matrixRows).hasSize(4);
		assertThat(matrixRows.get(0))
			.contains("C-00", "exact Dense cosine", "| 5 |", "Top-5");
		assertThat(matrixRows.get(1))
			.contains("C-01a/b", "Dense pool 10/20", "10/20", "Top-5");
		assertThat(matrixRows.get(2))
			.contains("C-02", "BM25-only", "| 5 |", "Top-5");
		assertThat(matrixRows.get(3))
			.contains("C-03", "BM25 + Dense", "每通道20", "Top-5");
		assertThat(new String(fixture.rules().bytes(), StandardCharsets.UTF_8))
			.contains("只嵌入一次后复用", "至少恢复2道原本不完整的可答题",
					"All-Evidence 总数与总体事实覆盖都不下降", "基础6题",
					"17项关键事实", "BM25-only 和 Hybrid 分别按同一门槛判断",
					"Dense 已满32/32", "不在看到饱和之后降低标准");
		assertThat(fixture.rules().sha256()).isEqualTo(RULES_SHA256);
	}

	private static Fixture fixture() throws IOException {
		ResourceFile dataset = resource(DATASET);
		ResourceFile manifest = resource(MANIFEST);
		ResourceFile rules = resource(RULES);
		ResourceFile details = resource(DETAILS);
		JsonNode datasetJson = MAPPER.readTree(dataset.bytes());
		JsonNode manifestJson = MAPPER.readTree(manifest.bytes());
		JsonNode detailsJson = MAPPER.readTree(details.bytes());
		Map<String, DocumentFile> documents = parseDocuments(datasetJson);
		List<Question> questions = parseQuestions(datasetJson, documents);
		return new Fixture(dataset, manifest, rules, details, datasetJson, manifestJson,
				detailsJson, documents, questions);
	}

	private static Map<String, DocumentFile> parseDocuments(JsonNode dataset) {
		Map<String, DocumentFile> documents = new LinkedHashMap<>();
		for (JsonNode node : dataset.path("documents")) {
			String id = requiredText(node, "id");
			String filename = requiredText(node, "filename");
			String text = requiredText(node, "text");
			String declaredHash = requiredText(node, "textSha256");
			String actualHash = sha256(text.getBytes(StandardCharsets.UTF_8));
			if (!declaredHash.equals(actualHash)) {
				throw new IllegalArgumentException("Document text hash mismatch: " + id);
			}
			if (!filename.equals(java.nio.file.Path.of(filename).getFileName().toString())) {
				throw new IllegalArgumentException("Document filename must be a basename: " + id);
			}
			if (documents.put(id, new DocumentFile(id, filename, text, actualHash)) != null) {
				throw new IllegalArgumentException("Duplicate document id: " + id);
			}
		}
		return Map.copyOf(documents);
	}

	private static List<Question> parseQuestions(JsonNode dataset,
			Map<String, DocumentFile> documents) {
		List<Question> questions = new ArrayList<>();
		Set<String> questionIds = new HashSet<>();
		for (JsonNode node : dataset.path("questions")) {
			String id = requiredText(node, "id");
			if (!questionIds.add(id)) {
				throw new IllegalArgumentException("Duplicate question id: " + id);
			}
			boolean answerable = node.path("answerable").asBoolean();
			String groundTruth = requiredText(node, "groundTruth");
			String unanswerableReason = node.path("unanswerableReason").asText("");
			for (JsonNode optional : node.path("optionalDocumentIds")) {
				if (!documents.containsKey(optional.asText())) {
					throw new IllegalArgumentException(
							"Unknown optional document for " + id + ": " + optional.asText());
				}
			}
			List<Fact> facts = new ArrayList<>();
			Set<String> factIds = new HashSet<>();
			for (JsonNode factNode : node.path("requiredFacts")) {
				String factId = requiredText(factNode, "id");
				if (!factIds.add(factId)) {
					throw new IllegalArgumentException(
							"Duplicate fact id for " + id + ": " + factId);
				}
				List<SupportFile> alternatives = new ArrayList<>();
				for (JsonNode support : factNode.path("alternatives")) {
					String documentId = requiredText(support, "documentId");
					DocumentFile document = documents.get(documentId);
					if (document == null) {
						throw new IllegalArgumentException(
								"Unknown support document: " + documentId);
					}
					String documentHash = requiredText(support, "documentSha256");
					if (!documentHash.equals(document.textSha256())) {
						throw new IllegalArgumentException(
								"Support document hash mismatch: " + id + "/" + factId);
					}
					int start = support.path("startOffset").asInt(-1);
					int end = support.path("endOffset").asInt(-1);
					String quote = requiredText(support, "quote");
					if (!codePointSubstring(document.text(), start, end).equals(quote)) {
						throw new IllegalArgumentException(
								"Support range does not match quote: " + id + "/" + factId);
					}
					alternatives.add(new SupportFile(documentId, documentHash, start, end,
							quote));
				}
				if (alternatives.isEmpty()) {
					throw new IllegalArgumentException("Fact has no support: " + id + "/" + factId);
				}
				facts.add(new Fact(factId, requiredText(factNode, "statement"),
						factNode.path("critical").asBoolean(),
						factNode.path("singleChunkCoverable").asBoolean(),
						List.copyOf(alternatives)));
			}
			if (answerable != !facts.isEmpty()) {
				throw new IllegalArgumentException("Answerable boundary mismatch: " + id);
			}
			if (!answerable && unanswerableReason.isBlank()) {
				throw new IllegalArgumentException("No-answer question needs a boundary: " + id);
			}
			if (groundTruth.isBlank()) {
				throw new IllegalArgumentException("Ground truth must be explicit: " + id);
			}
			questions.add(new Question(id, requiredText(node, "category"),
					requiredText(node, "difficulty"), requiredText(node, "language"),
					requiredText(node, "question"), answerable, groundTruth,
					unanswerableReason, List.copyOf(facts)));
		}
		return List.copyOf(questions);
	}

	private static Map<String, List<KnowledgeChunk>> chunkDocuments(
			Map<String, DocumentFile> documents) {
		KnowledgeChunker chunker = new KnowledgeChunker(600, 800, 80);
		Map<String, List<KnowledgeChunk>> chunks = new LinkedHashMap<>();
		for (DocumentFile document : documents.values()) {
			List<KnowledgeChunk> documentChunks = chunker.chunk(document.text());
			for (KnowledgeChunk chunk : documentChunks) {
				if (!codePointSubstring(document.text(), chunk.startOffset(),
						chunk.endOffset()).equals(chunk.text())) {
					throw new IllegalArgumentException(
							"Chunk offsets do not reproduce text: " + document.id());
				}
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

	private static List<RequiredFact> evaluationFacts(Question question) {
		return question.facts()
			.stream()
			.map(fact -> new RequiredFact(fact.id(), fact.alternatives()
				.stream()
				.map(AdvancedRagSelectionOfflineTests::supportRange)
				.toList()))
			.toList();
	}

	private static SupportRange supportRange(SupportFile support) {
		return new SupportRange(support.documentId(), support.startOffset(),
				support.endOffset(), support.quote());
	}

	private static List<ResearchChunk> minimumWitness(List<ResearchChunk> corpus,
			List<RequiredFact> facts, int limit) {
		LinkedHashMap<ChunkId, ResearchChunk> supporting = new LinkedHashMap<>();
		for (ResearchChunk chunk : corpus) {
			if (facts.stream()
				.anyMatch(fact -> AdvancedRagEvaluation.chunkSupportsFact(chunk, fact))) {
				supporting.put(chunk.id(), chunk);
			}
		}
		List<ResearchChunk> candidates = List.copyOf(supporting.values());
		for (int size = 1; size <= Math.min(limit, candidates.size()); size++) {
			List<ResearchChunk> witness = findCover(candidates, facts, size, 0,
					new ArrayList<>());
			if (witness != null) {
				return witness;
			}
		}
		return null;
	}

	private static List<ResearchChunk> findCover(List<ResearchChunk> candidates,
			List<RequiredFact> facts, int remaining, int start, List<ResearchChunk> selected) {
		if (remaining == 0) {
			return AdvancedRagEvaluation.coveredFactIds(selected, facts).size()
					== facts.size()
				? List.copyOf(selected)
				: null;
		}
		for (int index = start; index <= candidates.size() - remaining; index++) {
			selected.add(candidates.get(index));
			List<ResearchChunk> found = findCover(candidates, facts, remaining - 1,
					index + 1, selected);
			if (found != null) {
				return found;
			}
			selected.removeLast();
		}
		return null;
	}

	private static boolean contains(KnowledgeChunk chunk, SupportFile support) {
		return chunk.startOffset() <= support.startOffset()
				&& support.endOffset() <= chunk.endOffset();
	}

	private static <T> Map<String, Long> counts(List<T> values,
			Function<T, String> classifier) {
		return values.stream()
			.collect(Collectors.groupingBy(classifier, LinkedHashMap::new, Collectors.counting()));
	}

	private static Set<String> textSet(JsonNode array) {
		Set<String> values = new LinkedHashSet<>();
		for (JsonNode node : array) {
			values.add(node.asText());
		}
		return values;
	}

	private static String chunkId(String documentId, KnowledgeChunk chunk) {
		return documentId + ":" + chunk.startOffset() + "-" + chunk.endOffset();
	}

	private static String chunkKey(ChunkId id) {
		return id.documentId() + ":" + id.startOffset() + "-" + id.endOffset();
	}

	private static String codePointSubstring(String text, int start, int end) {
		int total = codePoints(text);
		if (start < 0 || end <= start || end > total) {
			throw new IllegalArgumentException("Invalid code-point range");
		}
		int begin = text.offsetByCodePoints(0, start);
		int finish = text.offsetByCodePoints(begin, end - start);
		return text.substring(begin, finish);
	}

	private static int codePoints(String value) {
		return value.codePointCount(0, value.length());
	}

	private static int ceilDiv(int dividend, int divisor) {
		return (dividend + divisor - 1) / divisor;
	}

	private static String requiredText(JsonNode node, String field) {
		String value = node.path(field).asText("");
		if (value.isBlank()) {
			throw new IllegalArgumentException("Missing required text: " + field);
		}
		return value;
	}

	private static ResourceFile resource(String path) throws IOException {
		try (InputStream input = AdvancedRagSelectionOfflineTests.class
			.getResourceAsStream(path)) {
			if (input == null) {
				throw new IOException("Missing test resource: " + path);
			}
			byte[] bytes = input.readAllBytes();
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

	private record ResourceFile(byte[] bytes, String sha256) {
	}

	private record DocumentFile(String id, String filename, String text, String textSha256) {
	}

	private record SupportFile(String documentId, String documentSha256, int startOffset,
			int endOffset, String quote) {
	}

	private record Fact(String id, String statement, boolean critical,
			boolean singleChunkCoverable, List<SupportFile> alternatives) {
	}

	private record Question(String id, String category, String difficulty, String language,
			String question, boolean answerable, String groundTruth,
			String unanswerableReason, List<Fact> facts) {
	}

	private record Fixture(ResourceFile dataset, ResourceFile manifest, ResourceFile rules,
			ResourceFile details, JsonNode datasetJson, JsonNode manifestJson,
			JsonNode detailsJson, Map<String, DocumentFile> documents,
			List<Question> questions) {
	}
}
