package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import dev.ragent.next.knowledge.AdvancedRagEvaluation.RequiredFact;
import dev.ragent.next.knowledge.AdvancedRagEvaluation.SupportRange;
import dev.ragent.next.knowledge.AdvancedRagScoring.ChunkId;
import dev.ragent.next.knowledge.AdvancedRagScoring.ResearchChunk;
import dev.ragent.next.knowledge.AdvancedRagScoring.ScoredChunk;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

class AdvancedRagResearchTests {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	@Test
	void tokenizerPreservesExactEntitiesAndChineseBoundaries() {
		List<String> entities = AdvancedRagLexicalTokenizer.tokenize(
				"Lumen Dock 12: E-441, 65 W, LD12-RST-07, K4E-T110");
		assertThat(entities).contains("lumen", "dock", "12", "e-441", "65", "w",
				"ld12-rst-07", "k4e-t110");

		assertThat(AdvancedRagLexicalTokenizer.tokenize("电池，接触"))
			.containsExactlyInAnyOrder("电", "池", "电池", "接", "触", "接触");
		assertThat(AdvancedRagLexicalTokenizer.tokenize("🧰")).isEmpty();
	}

	@Test
	void simpleLexicalBm25AndEmptyChannelsFollowFrozenRules() {
		List<ResearchChunk> corpus = List.of(
				chunk("a", 0, 18, "alpha alpha beta"),
				chunk("b", 0, 12, "beta gamma"),
				chunk("c", 0, 5, "delta"));
		List<ScoredChunk> simple = AdvancedRagScoring.simpleLexical(corpus, "beta", 5);
		assertThat(simple).extracting(item -> item.chunk().id().documentId())
			.containsExactly("a", "b");
		assertThat(simple).allSatisfy(item -> assertThat(item.score()).isEqualTo(1));
		assertThat(AdvancedRagScoring.simpleLexical(corpus, "not-present", 5)).isEmpty();
		assertThat(AdvancedRagScoring.bm25(corpus, "not-present", 1.2, 0.75, 5)).isEmpty();

		List<ScoredChunk> bm25 = AdvancedRagScoring.bm25(corpus, "alpha beta", 1.2, 0.75, 5);
		assertThat(bm25).hasSize(2);
		assertThat(bm25.getFirst().chunk().id().documentId()).isEqualTo("a");
		double expectedAlpha = Math.log(1 + 2.5 / 1.5)
				* (2 * 2.2 / (2 + 1.2 * (0.25 + 0.75 * 1.5)));
		double expectedBeta = Math.log(1 + 1.5 / 2.5)
				* (2.2 / (1 + 1.2 * (0.25 + 0.75 * 1.5)));
		assertThat(bm25.getFirst().score())
			.isCloseTo(expectedAlpha + expectedBeta, within(1e-12));
	}

	@Test
	void rrfIsDeterministicDeduplicatedAndGracefulWithAnEmptyChannel() {
		ResearchChunk a = chunk("a", 0, 5, "alpha");
		ResearchChunk b = chunk("b", 0, 5, "beta");
		ResearchChunk c = chunk("c", 0, 5, "gamma");
		List<ScoredChunk> dense = List.of(
				new ScoredChunk(a, 3), new ScoredChunk(b, 2), new ScoredChunk(c, 1));
		List<ScoredChunk> sparse = List.of(
				new ScoredChunk(c, 9), new ScoredChunk(a, 8), new ScoredChunk(a, 1));

		List<ScoredChunk> fused = AdvancedRagScoring.reciprocalRankFusion(
				List.of(dense, sparse), List.of(1.0, 1.0), 20, 5);
		assertThat(fused).extracting(item -> item.chunk().id().documentId())
			.containsExactly("a", "c", "b");
		assertThat(fused.getFirst().score())
			.isCloseTo(1.0 / 21 + 1.0 / 22, within(1e-12));

		List<ScoredChunk> emptySparse = AdvancedRagScoring.reciprocalRankFusion(
				List.of(dense, List.of()), List.of(1.0, 1.0), 20, 5);
		assertThat(emptySparse).extracting(item -> item.chunk().id().documentId())
			.containsExactly("a", "b", "c");
		assertThatThrownBy(() -> AdvancedRagScoring.reciprocalRankFusion(
				List.of(dense), List.of(-1.0), 20, 5))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void deterministicTiesUseStableDocumentAndCodePointIdentity() {
		List<ResearchChunk> corpus = List.of(
				chunk("b", 10, 20, "same"),
				chunk("a", 20, 30, "same"),
				chunk("a", 5, 15, "same"));
		List<ScoredChunk> ranked = AdvancedRagScoring.simpleLexical(corpus, "same", 5);
		assertThat(ranked).extracting(item -> item.chunk().id())
			.containsExactly(
					new ChunkId("a", 5, 15),
					new ChunkId("a", 20, 30),
					new ChunkId("b", 10, 20));
	}

	@Test
	void goldSupportsAlternativesJointFactsWrongFragmentsAndDuplicateChunks() {
		ResearchChunk a = chunk("a", 0, 30, "A supports both facts");
		ResearchChunk aWrong = chunk("a", 30, 60, "same document wrong fragment");
		ResearchChunk b = chunk("b", 0, 20, "B is an alternative for fact one");
		List<ResearchChunk> corpus = List.of(a, aWrong, b);
		List<RequiredFact> facts = List.of(
				new RequiredFact("f1", List.of(
						new SupportRange("a", 0, 10, "range a"),
						new SupportRange("b", 0, 10, "range b"))),
				new RequiredFact("f2", List.of(
						new SupportRange("a", 10, 20, "range a2"))));

		var oneFact = AdvancedRagEvaluation.evaluate(corpus, List.of(aWrong, b),
				List.of(aWrong, b), facts);
		assertThat(oneFact.coveredFactIds()).containsExactly("f1");
		assertThat(oneFact.missedFactIds()).containsExactly("f2");
		assertThat(oneFact.factAllEvidence()).isFalse();
		assertThat(oneFact.factRecall()).isEqualTo(0.5);
		assertThat(oneFact.documentAnyHit()).isTrue();
		assertThat(oneFact.documentMrr()).isEqualTo(1.0);

		var alternativesDeduped = AdvancedRagEvaluation.evaluate(corpus,
				List.of(a, b), List.of(a, b), facts);
		assertThat(alternativesDeduped.coveredFacts()).isEqualTo(2);
		assertThat(alternativesDeduped.factAllEvidence()).isTrue();
		assertThat(alternativesDeduped.ndcg()).isCloseTo(1.0, within(1e-12));

		var duplicates = AdvancedRagEvaluation.evaluate(corpus,
				List.of(a, a, b), List.of(a, a, b), facts);
		assertThat(duplicates.ndcg())
			.isCloseTo(alternativesDeduped.ndcg(), within(1e-12));
		assertThat(duplicates.candidateToContextLoss()).isZero();
	}

	@Test
	void existingChunkerOffsetsRemainUnicodeCodePoints() {
		String text = "🧰 Alpha. 电池接触。Omega.";
		List<KnowledgeChunk> chunks = new KnowledgeChunker(70, 90, 10).chunk(text);
		assertThat(chunks).hasSize(1);
		KnowledgeChunk chunk = chunks.getFirst();
		assertThat(text.offsetByCodePoints(0, chunk.startOffset())).isZero();
		assertThat(chunk.endOffset()).isEqualTo(text.codePointCount(0, text.length()));
	}

	@Test
	void frozenManifestAndFullOfflineStudyAreReproducible() throws Exception {
		validateManifest();
		String sourceCommit = environmentOrDefault(
				"RAGENT_F18_SOURCE_COMMIT", "TEST_STUDY_SOURCE");
		String command = environmentOrDefault(
				"RAGENT_F18_COMMAND", ".\\mvnw.cmd -q -Dtest=AdvancedRagResearchTests test");
		ObjectNode first = AdvancedRagOfflineStudy.run(sourceCommit, command);
		ObjectNode second = AdvancedRagOfflineStudy.run(sourceCommit, command);
		assertThat(MAPPER.writeValueAsString(first))
			.isEqualTo(MAPPER.writeValueAsString(second));

		assertThat(first.path("status").asText()).isEqualTo("OFFLINE_READY");
		assertThat(first.path("descriptiveStatusNotDone").asBoolean()).isTrue();
		assertThat(first.path("chunking").path("documentCount").asInt()).isEqualTo(8);
		assertThat(first.path("chunking").path("chunkCount").asInt()).isGreaterThan(8);
		assertThat(first.path("configSummaries").size()).isEqualTo(9);
		assertThat(first.path("questions").size()).isEqualTo(24);
		assertThat(first.path("comparisons").size()).isEqualTo(8);
		long hybridConfigs = 0;
		for (JsonNode config : first.path("configSummaries")) {
			if ("hybrid".equals(config.path("kind").asText())) {
				hybridConfigs++;
			}
			assertThat(config.path("metrics").path("answerableQuestions").asInt()).isEqualTo(18);
			assertThat(config.path("metrics").path("noAnswerQuestions").asInt()).isEqualTo(6);
		}
		assertThat(hybridConfigs).isEqualTo(4);
		JsonNode checkpointB = first.path("checkpointBRequest");
		assertThat(checkpointB.path("authorizationStatus").asText())
			.isEqualTo("NOT_GRANTED_THIS_CHECKPOINT");
		long ingestion = checkpointB.path("maxPhysicalApiEmbedCalls")
			.path("documentIngestion").asLong();
		long total = checkpointB.path("maxPhysicalApiEmbedCalls").path("total").asLong();
		assertThat(total).isEqualTo(ingestion + 24 + 2);
		assertThat(checkpointB.path("isolationPlan").path("downloadsAllowed").asBoolean())
			.isFalse();
		assertThat(checkpointB.path("isolationPlan").path("liveKeyOrGrant").asText())
			.isEqualTo("ABSENT");

		String evidenceDirectory = System.getenv("RAGENT_F18_EVIDENCE_DIR");
		if (evidenceDirectory != null && !evidenceDirectory.isBlank()) {
			Path directory = Path.of(evidenceDirectory);
			Files.createDirectories(directory);
			Path report = directory.resolve("offline-report.json");
			Files.writeString(report, MAPPER.writerWithDefaultPrettyPrinter()
				.writeValueAsString(first), StandardCharsets.UTF_8);
			Path checkpointBRequestPath = directory.resolve("checkpoint-b-request.json");
			Files.writeString(checkpointBRequestPath, MAPPER.writerWithDefaultPrettyPrinter()
				.writeValueAsString(first.path("checkpointBRequest")), StandardCharsets.UTF_8);
			System.out.println("F18_OFFLINE_REPORT=" + report.toAbsolutePath());
		}
	}

	private static String environmentOrDefault(String name, String fallback) {
		String value = System.getenv(name);
		return value == null || value.isBlank() ? fallback : value;
	}

	private void validateManifest() throws Exception {
		JsonNode manifest = MAPPER.readTree(bytes(AdvancedRagOfflineStudy.MANIFEST_RESOURCE));
		Map<String, String> expected = new java.util.LinkedHashMap<>();
		for (JsonNode file : manifest.path("files")) {
			expected.put(file.path("path").asText(), file.path("sha256").asText());
		}
		assertThat(expected).containsOnlyKeys(
				"f18-advanced-rag-calibration-v1.json",
				"f18-advanced-rag-offline-rules-v1.json");
		assertThat(expected.get("f18-advanced-rag-calibration-v1.json"))
			.isEqualTo(sha256(bytes(AdvancedRagOfflineStudy.CALIBRATION_RESOURCE)));
		assertThat(expected.get("f18-advanced-rag-offline-rules-v1.json"))
			.isEqualTo(sha256(bytes(AdvancedRagOfflineStudy.RULES_RESOURCE)));
	}

	private static byte[] bytes(String resource) throws Exception {
		try (InputStream input = AdvancedRagResearchTests.class.getResourceAsStream(resource)) {
			assertThat(input).isNotNull();
			return input.readAllBytes();
		}
	}

	private static String sha256(byte[] bytes) throws Exception {
		return HexFormat.of().formatHex(
				MessageDigest.getInstance("SHA-256").digest(bytes));
	}

	private static ResearchChunk chunk(String documentId, int start, int end, String text) {
		return new ResearchChunk(new ChunkId(documentId, start, end), text);
	}
}
