package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import dev.ragent.next.knowledge.AdvancedRagEvaluation.Metrics;
import dev.ragent.next.knowledge.AdvancedRagEvaluation.RequiredFact;
import dev.ragent.next.knowledge.AdvancedRagScoring.ResearchChunk;
import dev.ragent.next.knowledge.AdvancedRagScoring.ScoredChunk;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

class AdvancedRagSelectionV11Tests {

	private static final ObjectMapper MAPPER = new ObjectMapper();
	private static final String V1_DATASET =
			"/rag/research/f18/selection-v1/selection-dataset-v1.json";
	private static final String V11_DATASET = AdvancedRagSelectionStudy.DATASET_RESOURCE;

	@Test
	void v11ChangesOnlyTheAcceptedQuestionAndPreservesAllOtherInputs() throws Exception {
		JsonNode v1 = json(V1_DATASET);
		JsonNode v11 = json(V11_DATASET);
		AdvancedRagSelectionStudy.Fixture fixture = AdvancedRagSelectionStudy.load();

		assertThat(sha256(resource(V1_DATASET)))
			.isEqualTo("2f5be3a57d0a5e9804086152e6dcccac53ee21cd0753dbebfd444bdd42d26ad1");
		assertThat(sha256(resource(V11_DATASET)))
			.isEqualTo(AdvancedRagSelectionStudy.DATASET_SHA256);
		assertThat(v11.path("datasetId").asText())
			.isEqualTo("f18-business-selection-v1.1");
		assertThat(v1.path("documents")).isEqualTo(v11.path("documents"));

		JsonNode v1Question = question(v1, "s37").deepCopy();
		JsonNode v11Question = question(v11, "s37").deepCopy();
		assertThat(v11Question.path("question").asText())
			.isEqualTo("我想用 Orbit 8 Pro 搭配第三方 XQ-77 充电器，这个组合实际能协商到多少瓦的充电功率？");
		assertThat(v11Question.path("groundTruth").asText())
			.isEqualTo("无法确定具体协商功率。Orbit 8 Pro 的额定上限为65W，但缺少 XQ-77 的协议、输出规格和线材资料，不能将额定上限视为实际功率。");
		assertThat(v11Question.path("answerable").asBoolean()).isFalse();
		assertThat(v11Question.path("requiredFacts").size()).isZero();
		assertThat(v11Question.path("optionalDocumentIds"))
			.isEqualTo(v1Question.path("optionalDocumentIds"));

		((ObjectNode) v11Question).remove("question");
		((ObjectNode) v11Question).remove("groundTruth");
		((ObjectNode) v1Question).remove("question");
		((ObjectNode) v1Question).remove("groundTruth");
		assertThat(v11Question).isEqualTo(v1Question);

		ArrayNode v1Questions = (ArrayNode) v1.path("questions").deepCopy();
		ArrayNode v11Questions = (ArrayNode) v11.path("questions").deepCopy();
		removeQuestion(v1Questions, "s37");
		removeQuestion(v11Questions, "s37");
		assertThat(v11Questions).isEqualTo(v1Questions);
		assertThat(fixture.questions()).hasSize(40);
	}

	@Test
	void revisedBudgetStillRequiresExactlySeventyTwoEmbeds() throws Exception {
		AdvancedRagSelectionStudy.Fixture fixture = AdvancedRagSelectionStudy.load();
		List<String> inputs = AdvancedRagSelectionStudy.embeddingInputs(fixture);

		assertThat(AdvancedRagSelectionStudy.ingestionRequests(fixture)).isEqualTo(30);
		assertThat(fixture.questions()).hasSize(40);
		assertThat(AdvancedRagSelectionStudy.ingestionRequests(fixture)
				+ fixture.questions().size() + 2).isEqualTo(72);
		assertThat(inputs.stream()
			.mapToInt(value -> value.codePointCount(0, value.length()))
			.sum()).isEqualTo(31170);
		assertThat(inputs.stream()
			.mapToInt(value -> value.getBytes(StandardCharsets.UTF_8).length)
			.sum()).isEqualTo(44444);
		assertThat(inputs.stream()
			.mapToInt(value -> value.codePointCount(0, value.length()))
			.max()
			.orElseThrow()).isEqualTo(799);
		assertThat(fixture.questions()
			.stream()
			.mapToInt(question -> question.question()
				.codePointCount(0, question.question().length()))
			.max()
			.orElseThrow()).isEqualTo(181);
	}

	@Test
	void fixedMatrixEvaluatesFromOneDenseAndOneBm25Computation() throws Exception {
		AdvancedRagSelectionStudy.Fixture fixture = AdvancedRagSelectionStudy.load();
		List<Double> denseScores = fixture.corpus()
			.stream()
			.map(chunk -> (double) (fixture.corpus().size()
					- fixture.corpus().indexOf(chunk)))
			.toList();
		List<ScoredChunk> dense = AdvancedRagSelectionStudy.dense(
				fixture.corpus(), denseScores);

		assertThat(fixture.rules().configs())
			.extracting(AdvancedRagSelectionStudy.Config::id)
			.containsExactly("C-00", "C-01a", "C-01b", "C-02", "C-03");
		assertThat(fixture.rules().configs())
			.extracting(AdvancedRagSelectionStudy.Config::kind)
			.containsExactly("dense", "dense", "dense", "bm25", "hybrid");

		int answerable = 0;
		for (AdvancedRagSelectionStudy.Question question : fixture.questions()) {
			AdvancedRagSelectionStudy.Evaluation evaluation =
					AdvancedRagSelectionStudy.evaluate(fixture, question, dense);
			assertThat(evaluation.outcomesByConfig().keySet())
				.containsExactlyInAnyOrder("C-00", "C-01a", "C-01b", "C-02", "C-03");
			assertThat(evaluation.bm25Nanos()).isNotNegative();
			assertThat(evaluation.rrfNanos()).isNotNegative();
			for (AdvancedRagSelectionStudy.Outcome outcome :
					evaluation.outcomesByConfig().values()) {
				assertThat(outcome.finalRanking()).hasSizeLessThanOrEqualTo(5);
				if (question.answerable()) {
					assertThat(outcome.metrics()).isNotNull();
				}
				else {
					assertThat(outcome.metrics()).isNull();
				}
			}
			assertThat(evaluation.outcomesByConfig().get("C-00").candidateRaw()).isEqualTo(5);
			assertThat(evaluation.outcomesByConfig().get("C-01a").candidateRaw()).isEqualTo(10);
			assertThat(evaluation.outcomesByConfig().get("C-01b").candidateRaw()).isEqualTo(20);
			assertThat(evaluation.outcomesByConfig().get("C-02").candidateRaw())
				.isBetween(0, 5);
			if (question.answerable()) {
				answerable++;
			}
		}
		assertThat(answerable).isEqualTo(32);
	}

	@Test
	void saturatedDenseKeepsDenseWithoutAnAlternativeBenefitPath() throws Exception {
		AdvancedRagSelectionStudy.Fixture fixture = AdvancedRagSelectionStudy.load();
		List<AdvancedRagSelectionStudy.QuestionEvaluation> evaluations =
				completeEvaluations(fixture, 32);

		AdvancedRagSelectionStudy.Promotion promotion =
				AdvancedRagSelectionStudy.promote(fixture, evaluations);

		assertThat(promotion.denseSaturated()).isTrue();
		assertThat(promotion.baselineAllEvidence()).isEqualTo(32);
		assertThat(promotion.hybridCoverageAdvantage()).isZero();
		assertThat(promotion.decision()).isEqualTo("KEEP_DENSE_DUE_TO_SATURATION");
	}

	@Test
	void equalQualifiedCoveragePrefersBm25WithoutRankingThresholds() throws Exception {
		AdvancedRagSelectionStudy.Fixture fixture = AdvancedRagSelectionStudy.load();
		List<AdvancedRagSelectionStudy.QuestionEvaluation> evaluations =
				recoverTwoEvaluations(fixture);

		AdvancedRagSelectionStudy.Promotion promotion =
				AdvancedRagSelectionStudy.promote(fixture, evaluations);

		assertThat(promotion.denseSaturated()).isFalse();
		assertThat(promotion.gates().get("C-02").passed()).isTrue();
		assertThat(promotion.gates().get("C-03").passed()).isTrue();
		assertThat(promotion.gates().get("C-02").restoredIncomplete()).isEqualTo(2);
		assertThat(promotion.gates().get("C-03").restoredIncomplete()).isEqualTo(2);
		assertThat(promotion.hybridCoverageAdvantage()).isZero();
		assertThat(promotion.decision())
			.isEqualTo("PREFER_BM25_NO_HYBRID_COVERAGE_ADVANTAGE");
	}

	private static List<AdvancedRagSelectionStudy.QuestionEvaluation> completeEvaluations(
			AdvancedRagSelectionStudy.Fixture fixture, int count) {
		List<AdvancedRagSelectionStudy.QuestionEvaluation> evaluations = new ArrayList<>();
		for (int index = 0; index < count; index++) {
			evaluations.add(evaluation(fixture.questions().get(index), true, true, true));
		}
		return List.copyOf(evaluations);
	}

	private static List<AdvancedRagSelectionStudy.QuestionEvaluation> recoverTwoEvaluations(
			AdvancedRagSelectionStudy.Fixture fixture) {
		List<AdvancedRagSelectionStudy.QuestionEvaluation> evaluations = new ArrayList<>();
		for (int index = 0; index < 32; index++) {
			boolean baseline = index >= 2;
			evaluations.add(evaluation(fixture.questions().get(index), baseline, true, true));
		}
		return List.copyOf(evaluations);
	}

	private static AdvancedRagSelectionStudy.QuestionEvaluation evaluation(
			AdvancedRagSelectionStudy.Question source, boolean c00, boolean c02, boolean c03) {
		AdvancedRagSelectionStudy.Fact sourceFact = new AdvancedRagSelectionStudy.Fact(
				"f1", "promotion fixture", false,
				new RequiredFact("f1", List.of(
						new AdvancedRagEvaluation.SupportRange("x", 0, 1, "x"))));
		AdvancedRagSelectionStudy.Question question = new AdvancedRagSelectionStudy.Question(
				source.id(), source.category(), source.difficulty(), source.language(),
				source.question(), source.groundTruth(), true, List.of(sourceFact));
		Map<String, AdvancedRagSelectionStudy.Outcome> outcomes = Map.of(
				"C-00", outcome(question, c00),
				"C-02", outcome(question, c02),
				"C-03", outcome(question, c03));
		return new AdvancedRagSelectionStudy.QuestionEvaluation(question,
				new AdvancedRagSelectionStudy.Evaluation(outcomes, 0, 0));
	}

	private static AdvancedRagSelectionStudy.Outcome outcome(
			AdvancedRagSelectionStudy.Question question, boolean covered) {
		Set<String> coveredIds = covered ? Set.of("f1") : Set.of();
		Metrics metrics = new Metrics(covered, covered ? 1.0 : 0.0, 1,
				covered ? 1 : 0, covered ? 1.0 : 0.0, covered, 1.0, covered ? 1 : 0,
				0, coveredIds, covered ? Set.of() : Set.of("f1"), Set.of());
		return new AdvancedRagSelectionStudy.Outcome(null, 0, 0, List.of(), metrics, Map.of());
	}

	private static JsonNode question(JsonNode dataset, String id) {
		for (JsonNode question : dataset.path("questions")) {
			if (id.equals(question.path("id").asText())) {
				return question;
			}
		}
		throw new IllegalArgumentException("Missing question: " + id);
	}

	private static void removeQuestion(ArrayNode questions, String id) {
		for (int index = 0; index < questions.size(); index++) {
			if (id.equals(questions.get(index).path("id").asText())) {
				questions.remove(index);
				return;
			}
		}
		throw new IllegalArgumentException("Missing question: " + id);
	}

	private static JsonNode json(String path) throws Exception {
		return MAPPER.readTree(resource(path));
	}

	private static byte[] resource(String path) throws Exception {
		try (InputStream input =
				AdvancedRagSelectionV11Tests.class.getResourceAsStream(path)) {
			assertThat(input).isNotNull();
			return input.readAllBytes();
		}
	}

	private static String sha256(byte[] bytes) throws Exception {
		return java.util.HexFormat.of().formatHex(
				java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
	}
}
