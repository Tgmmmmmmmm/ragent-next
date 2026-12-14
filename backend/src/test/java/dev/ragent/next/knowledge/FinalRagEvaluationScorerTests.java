package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.math.BigDecimal;
import java.util.List;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

class FinalRagEvaluationScorerTests {

	private final ObjectMapper objectMapper = new ObjectMapper();

	@Test
	void acceptsRequiredNegativeAndBoundedFactsWithoutABlanketNegationVeto() throws Exception {
		JsonNode v1 = dataset(FinalRagEvaluationDatasetTests.FINAL_RESOURCE);
		JsonNode v2 = dataset(FinalRagEvaluationV2DatasetTests.DATASET_RESOURCE);
		JsonNode scoringRules = dataset("/rag/eval/f17-final-v2-scoring-v2.json");
		JsonNode crossDocument = question(v1, "f25");
		JsonNode forbidden = objectMapper.readTree("""
				[
				  ["do not last 21 days", "don't last 21 days"],
				  ["fee is not 2 USD per day", "fee isn't 2 USD per day"]
				]
				""");

		assertThat(FinalRagEvaluationScorer.answerCorrect(crossDocument, forbidden,
				"Loans last 21 days and late parcels cost 2 USD per day.")).isTrue();
		assertThat(FinalRagEvaluationScorer.answerCorrect(crossDocument, forbidden,
				"Loans do not last 21 days and the fee is not 2 USD per day.")).isFalse();
		assertThat(FinalRagEvaluationScorer.answerCorrect(crossDocument, forbidden,
				"Loans don't last 21 days and the fee isn't 2 USD per day.")).isFalse();

		assertThat(FinalRagEvaluationScorer.answerCorrect(question(v2, "v2-q05"),
				forbidden(scoringRules, "v2-q05"),
				"A cabin bag may measure no more than 50 × 40 × 20 cm and weigh no more than 8 kg [1]."))
			.isTrue();
		assertThat(FinalRagEvaluationScorer.answerCorrect(question(v2, "v2-q16"),
				forbidden(scoringRules, "v2-q16"),
				"Up to three pets may accompany one passenger [1]. Assistance dogs are not subject "
						+ "to the three-pet limit [1]."))
			.isTrue();
		assertThat(FinalRagEvaluationScorer.answerCorrect(question(v2, "v2-q16"),
				forbidden(scoringRules, "v2-q16"),
				"No more than three pets may accompany one passenger."))
			.isTrue();
		assertThat(FinalRagEvaluationScorer.answerCorrect(question(v2, "v2-q16"),
				forbidden(scoringRules, "v2-q16"),
				"Up to three pets may accompany one passenger; a passenger may not bring four pets."))
			.isTrue();
		assertThat(FinalRagEvaluationScorer.answerCorrect(question(v2, "v2-q16"),
				forbidden(scoringRules, "v2-q16"),
				"Up to three pets may accompany one passenger, but a passenger may bring four pets."))
			.isFalse();
		assertThat(FinalRagEvaluationScorer.answerCorrect(question(v2, "v2-q19"),
				forbidden(scoringRules, "v2-q19"),
				"Yes. Folding bicycles may be carried at any departure and do not need a "
						+ "reservation [1]."))
			.isTrue();
		assertThat(FinalRagEvaluationScorer.answerCorrect(question(v2, "v2-q21"),
				forbidden(scoringRules, "v2-q21"),
				"Prescription medicines should stay with the passenger and are not counted toward "
						+ "the cabin-bag allowance [1]."))
			.isTrue();
		assertThat(FinalRagEvaluationScorer.answerCorrect(question(v2, "v2-q22"),
				forbidden(scoringRules, "v2-q22"),
				"No. During an amber high-wind warning, all open-deck areas close to passengers [1]."))
			.isTrue();
		assertThat(FinalRagEvaluationScorer.answerCorrect(question(v2, "v2-q27"),
				forbidden(scoringRules, "v2-q27"),
				"No. The hold area does not accept compressed-gas cylinders [2]. Separately, "
						+ "e-scooter batteries are prohibited on board [1]."))
			.isTrue();
		assertThat(FinalRagEvaluationScorer.answerCorrect(question(v2, "v2-q28"),
				forbidden(scoringRules, "v2-q28"),
				"No. During an amber high-wind warning, all open-deck areas close to passengers [1], "
						+ "and deck 1 is the lower outdoor deck where pets must remain leashed [2]."))
			.isTrue();
	}

	@Test
	void rejectsAnExplicitQuestionLevelContradiction() throws Exception {
		JsonNode v2 = dataset(FinalRagEvaluationV2DatasetTests.DATASET_RESOURCE);
		ObjectNode question = question(v2, "v2-q19").deepCopy();
		question.set("forbiddenAnswerGroups", objectMapper.readTree("""
				[["folding bicycles need a reservation"]]
				"""));

		assertThat(FinalRagEvaluationScorer.answerCorrect(question,
				"Folding bicycles do not need a reservation at any departure, but folding bicycles "
						+ "need a reservation at every departure."))
			.isFalse();
		assertThat(FinalRagEvaluationScorer.evaluate(question,
				question.path("forbiddenAnswerGroups"),
				"Folding bicycles do not need a reservation at any departure, but folding bicycles "
						+ "need a reservation at every departure.").reason())
			.isEqualTo("FORBIDDEN_ANSWER_GROUP");
	}

	@Test
	void preservesV1AndExactNoAnswerContracts() throws Exception {
		JsonNode v1 = dataset(FinalRagEvaluationDatasetTests.FINAL_RESOURCE);
		JsonNode v2 = dataset(FinalRagEvaluationV2DatasetTests.DATASET_RESOURCE);
		JsonNode noAnswer = question(v1, "f33");
		String boundedAnswer =
				"A cabin bag may measure no more than 50 × 40 × 20 cm and weigh no more than 8 kg.";

		assertThat(FinalRagEvaluationScorerV1.answerCorrect(question(v2, "v2-q05"), boundedAnswer))
			.isFalse();
		assertThat(FinalRagEvaluationScorer.answerCorrect(question(v2, "v2-q05"), boundedAnswer))
			.isTrue();
		assertThat(FinalRagEvaluationScorer.answerCorrect(noAnswer, "INSUFFICIENT_EVIDENCE")).isTrue();
		assertThat(FinalRagEvaluationScorer.citationSupported(noAnswer, List.of())).isTrue();
		assertThat(FinalRagEvaluationScorer.answerCorrect(noAnswer,
				"The pass has a two-year warranty.")).isFalse();
		assertThat(FinalRagEvaluationScorer.answerCorrect(noAnswer,
				"INSUFFICIENT_EVIDENCE. The pass has a two-year warranty.")).isFalse();
	}

	@Test
	void stillSummarizesMetrics() {
		FinalRagEvaluationScorer.Summary summary = FinalRagEvaluationScorer.summarize(List.of(
				new FinalRagEvaluationScorer.QuestionResult(
						"f25", true, true, false, true, 1,
						new BigDecimal("0.0001"), BigDecimal.ZERO, 0, 120),
				new FinalRagEvaluationScorer.QuestionResult(
						"f33", false, true, true, true, 0,
						BigDecimal.ZERO, new BigDecimal("0.001"), 1, 90)));

		assertThat(summary.answerAccuracy()).isEqualTo(1);
		assertThat(summary.refusalRate()).isEqualTo(1);
		assertThat(summary.citationSupportRate()).isEqualTo(1);
		assertThat(summary.calls()).isEqualTo(1);
		assertThat(summary.unknownReservations()).isEqualTo(1);
		assertThat(summary.committedCostUsd()).isEqualByComparingTo("0.0011");
	}

	private JsonNode dataset(String resource) throws Exception {
		try (InputStream input = getClass().getResourceAsStream(resource)) {
			assertThat(input).isNotNull();
			return objectMapper.readTree(input);
		}
	}

	private static ObjectNode question(JsonNode dataset, String id) {
		for (JsonNode question : dataset.path("questions")) {
			if (id.equals(question.path("id").asText())) {
				return (ObjectNode) question;
			}
		}
		throw new AssertionError("Missing question " + id);
	}

	private static JsonNode forbidden(JsonNode scoringRules, String id) {
		return scoringRules.path("questions").path(id).path("forbiddenAnswerGroups");
	}
}
