package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

class FinalRagEvaluationScorerV2OfflineTests {

	private static final String SCORING_RULES_RESOURCE =
			"/rag/eval/f17-final-v2-scoring-v2.json";
	private static final Set<String> V1_NEGATION_FALSE_POSITIVES = Set.of(
			"v2-q05", "v2-q16", "v2-q19", "v2-q21", "v2-q22", "v2-q27", "v2-q28");

	private final ObjectMapper objectMapper = new ObjectMapper();

	@Test
	@EnabledIfEnvironmentVariable(named = "RAGENT_RUN2_REPORT_PATH", matches = ".+")
	void scoresOriginalRun2AnswersWithoutCallingAModel() throws Exception {
		Path reportPath = Path.of(requiredEnvironment("RAGENT_RUN2_REPORT_PATH"));
		byte[] reportBytes = Files.readAllBytes(reportPath);
		JsonNode run2 = objectMapper.readTree(reportBytes);
		byte[] datasetBytes = resource(FinalRagEvaluationV2DatasetTests.DATASET_RESOURCE);
		JsonNode dataset = objectMapper.readTree(datasetBytes);
		byte[] scoringRulesBytes = resource(SCORING_RULES_RESOURCE);
		JsonNode scoringRules = objectMapper.readTree(scoringRulesBytes);

		int oldCorrect = 0;
		int newCorrect = 0;
		int oldNoAnswerCorrect = 0;
		int newNoAnswerCorrect = 0;
		int humanPending = 0;
		List<ObjectNode> comparisons = new ArrayList<>();
		for (JsonNode result : run2.path("results")) {
			String id = result.path("id").asText();
			JsonNode question = question(dataset, id);
			String answer = result.path("answer").asText();
			boolean v1Correct = FinalRagEvaluationScorerV1.answerCorrect(question, answer);
			assertThat(v1Correct).isEqualTo(result.path("answerCorrect").asBoolean());
			JsonNode forbidden = scoringRules.path("questions").path(id)
				.path("forbiddenAnswerGroups");
			FinalRagEvaluationScorer.Evaluation evaluation =
					FinalRagEvaluationScorer.evaluate(question, forbidden, answer);
			boolean v2Correct = evaluation.correct();
			if (question.path("answerable").asBoolean()) {
				if (v1Correct) {
					oldCorrect++;
				}
				if (v2Correct) {
					newCorrect++;
				}
			}
			else {
				if (v1Correct) {
					oldNoAnswerCorrect++;
				}
				if (v2Correct) {
					newNoAnswerCorrect++;
				}
			}
			String disposition = "HUMAN_REVIEW_REQUIRED".equals(result.path("manualDisposition").asText())
					|| "v2-q28".equals(id) ? "HUMAN_REVIEW_REQUIRED" : "AUTOMATIC";
			if ("HUMAN_REVIEW_REQUIRED".equals(disposition) && v2Correct) {
				humanPending++;
			}
			ObjectNode comparison = objectMapper.createObjectNode();
			comparison.put("id", id);
			comparison.put("answerable", question.path("answerable").asBoolean());
			comparison.put("question", result.path("question").asText());
			comparison.put("answer", answer);
			comparison.put("oldAnswerCorrectV1", v1Correct);
			comparison.put("newAnswerCorrectV2", v2Correct);
			comparison.put("newEvaluationReason", evaluation.reason());
			comparison.set("matchedRequiredGroups",
					objectMapper.valueToTree(evaluation.matchedRequiredGroups()));
			comparison.set("missingRequiredGroups",
					objectMapper.valueToTree(evaluation.missingRequiredGroups()));
			comparison.set("matchedForbiddenGroups",
					objectMapper.valueToTree(evaluation.matchedForbiddenGroups()));
			comparison.put("oldFailureReason", v1Correct ? "" : "GLOBAL_NEGATION_VETO");
			comparison.put("comparisonReason", comparisonReason(id, v1Correct, v2Correct));
			comparison.put("disposition", disposition);
			if ("v2-q28".equals(id)) {
				comparison.put("manualNote",
						"Cross-document answer appears supported, but q28 remains pending human confirmation.");
			}
			comparisons.add(comparison);
		}

		assertThat(comparisons).hasSize(40);
		assertThat(oldCorrect).isEqualTo(25);
		assertThat(newCorrect).isEqualTo(32);
		assertThat(oldNoAnswerCorrect).isEqualTo(8);
		assertThat(newNoAnswerCorrect).isEqualTo(8);
		assertThat(humanPending).isEqualTo(1);
		assertThat(comparisons.stream()
			.filter(item -> item.path("answerable").asBoolean()
					&& item.path("oldAnswerCorrectV1").asBoolean())
			.count()).isEqualTo(25);
		assertThat(comparisons.stream()
			.filter(item -> V1_NEGATION_FALSE_POSITIVES.contains(item.path("id").asText()))
			.allMatch(item -> !item.path("oldAnswerCorrectV1").asBoolean()
					&& item.path("newAnswerCorrectV2").asBoolean()))
			.isTrue();

		ObjectNode report = objectMapper.createObjectNode();
		report.put("status", "OFFLINE_SCORING_COMPLETE_NOT_FINAL_ACCEPTANCE");
		report.put("scorerVersion", 2);
		report.put("sourceRun2ReportSha256", sha256(reportBytes));
		report.put("frozenDatasetSha256", sha256(datasetBytes));
		report.put("scoringRulesSha256", sha256(scoringRulesBytes));
		report.put("oldCorrect", oldCorrect);
		report.put("oldAnswerable", 32);
		report.put("oldAnswerAccuracy", (double) oldCorrect / 32);
		report.put("newCorrect", newCorrect);
		report.put("newAnswerable", 32);
		report.put("newAnswerAccuracy", (double) newCorrect / 32);
		report.put("oldNoAnswerCorrect", oldNoAnswerCorrect);
		report.put("newNoAnswerCorrect", newNoAnswerCorrect);
		report.put("newNoAnswerTotal", 8);
		report.put("humanReviewPending", humanPending);
		report.set("v1NegationFalsePositives", objectMapper.valueToTree(
				V1_NEGATION_FALSE_POSITIVES.stream().sorted().toList()));
		report.put("modelCalls", 0);
		report.put("originalRun2ReportModified", false);
		report.put("frozenDatasetModified", false);
		report.set("questions", objectMapper.valueToTree(comparisons));

		String output = System.getenv("RAGENT_SCORER_V2_OUTPUT");
		if (output != null && !output.isBlank()) {
			Path path = Path.of(output);
			if (path.getParent() != null) {
				Files.createDirectories(path.getParent());
			}
			Files.writeString(path, objectMapper.writerWithDefaultPrettyPrinter()
					.writeValueAsString(report), StandardCharsets.UTF_8);
		}
		System.out.printf(
				"SCORER_V2_OFFLINE old=%d/32 new=%d/32 noAnswerOld=%d/8 noAnswerNew=%d/8 "
						+ "humanPending=%d%n",
				oldCorrect, newCorrect, oldNoAnswerCorrect, newNoAnswerCorrect, humanPending);
	}

	private static String comparisonReason(String id, boolean oldCorrect, boolean newCorrect) {
		if (oldCorrect == newCorrect) {
			return oldCorrect ? "UNCHANGED_CORRECT" : "UNCHANGED_INCORRECT";
		}
		if (!oldCorrect && newCorrect && V1_NEGATION_FALSE_POSITIVES.contains(id)) {
			return "V1_GLOBAL_NEGATION_FALSE_POSITIVE_V2_REQUIRED_GROUPS_MATCHED";
		}
		return "SCORE_CHANGED";
	}

	private byte[] resource(String name) throws Exception {
		try (InputStream input = getClass().getResourceAsStream(name)) {
			assertThat(input).isNotNull();
			return input.readAllBytes();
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

	private static String requiredEnvironment(String name) {
		String value = System.getenv(name);
		if (value == null || value.isBlank()) {
			throw new IllegalStateException(name + " is required");
		}
		return value;
	}

	private static String sha256(byte[] bytes) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
	}
}
