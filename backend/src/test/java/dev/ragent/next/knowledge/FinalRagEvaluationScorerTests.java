package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.math.BigDecimal;
import java.util.List;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class FinalRagEvaluationScorerTests {

	private final ObjectMapper objectMapper = new ObjectMapper();

	@Test
	void scoresAnswersEvidenceRefusalCallsAndCosts() throws Exception {
		JsonNode dataset = dataset();
		JsonNode crossDocument = question(dataset, "f25");
		JsonNode noAnswer = question(dataset, "f33");

		assertThat(FinalRagEvaluationScorer.answerCorrect(crossDocument,
				"Loans last 21 days and late parcels cost 2 USD per day.")).isTrue();
		assertThat(FinalRagEvaluationScorer.citationSupported(crossDocument,
				List.of("library", "parcel-locker"))).isTrue();
		assertThat(FinalRagEvaluationScorer.citationSupported(crossDocument,
				List.of("library"))).isFalse();
		assertThat(FinalRagEvaluationScorer.citationSupported(crossDocument,
				List.of("library", "parcel-locker", "museum"))).isFalse();
		assertThat(FinalRagEvaluationScorer.answerCorrect(crossDocument,
				"Loans do not last 21 days and the fee is not 2 USD per day.")).isFalse();
		assertThat(FinalRagEvaluationScorer.answerCorrect(crossDocument,
				"Loans don't last 21 days and the fee isn't 2 USD per day.")).isFalse();
		assertThat(FinalRagEvaluationScorer.answerCorrect(noAnswer,
				"INSUFFICIENT_EVIDENCE")).isTrue();
		assertThat(FinalRagEvaluationScorer.citationSupported(noAnswer, List.of())).isTrue();
		assertThat(FinalRagEvaluationScorer.answerCorrect(noAnswer,
				"The pass has a two-year warranty.")).isFalse();
		assertThat(FinalRagEvaluationScorer.answerCorrect(noAnswer,
				"INSUFFICIENT_EVIDENCE. The pass has a two-year warranty.")).isFalse();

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

	private JsonNode dataset() throws Exception {
		try (InputStream input = getClass().getResourceAsStream(
				FinalRagEvaluationDatasetTests.FINAL_RESOURCE)) {
			assertThat(input).isNotNull();
			return objectMapper.readTree(input);
		}
	}

	private static JsonNode question(JsonNode dataset, String id) {
		for (JsonNode question : dataset.path("questions")) {
			if (id.equals(question.path("id").asText())) {
				return question;
			}
		}
		throw new AssertionError("Missing question " + id);
	}
}
