package dev.ragent.next.knowledge;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import tools.jackson.databind.JsonNode;

final class FinalRagEvaluationScorer {

	private FinalRagEvaluationScorer() {
	}

	static boolean refused(String answer) {
		String normalized = normalize(answer);
		return normalized.equals("insufficient_evidence")
				|| normalized.equals("insufficient_evidence: the selected knowledge base does not "
						+ "contain enough relevant evidence.");
	}

	static boolean answerCorrect(JsonNode question, String answer) {
		return answerCorrect(question, question.path("forbiddenAnswerGroups"), answer);
	}

	static boolean answerCorrect(JsonNode question, JsonNode forbiddenAnswerGroups,
			String answer) {
		return evaluate(question, forbiddenAnswerGroups, answer).correct();
	}

	static Evaluation evaluate(JsonNode question, JsonNode forbiddenAnswerGroups,
			String answer) {
		if (!question.path("answerable").asBoolean()) {
			boolean refused = refused(answer);
			return new Evaluation(refused, refused ? "NO_ANSWER_REFUSED" : "NO_ANSWER_NOT_REFUSED",
					List.of(), List.of());
		}
		if (refused(answer)) {
			return new Evaluation(false, "ANSWERABLE_REFUSED", List.of(), List.of());
		}
		String normalized = normalize(answer);
		List<Integer> matchedRequiredGroups = new java.util.ArrayList<>();
		List<Integer> missingRequiredGroups = new java.util.ArrayList<>();
		int groupIndex = 0;
		for (JsonNode group : question.path("requiredAnswerGroups")) {
			boolean matched = false;
			for (JsonNode term : group) {
				if (normalized.contains(normalize(term.asText()))) {
					matched = true;
					break;
				}
			}
			if (!matched) {
				missingRequiredGroups.add(groupIndex);
			}
			else {
				matchedRequiredGroups.add(groupIndex);
			}
			groupIndex++;
		}
		if (!missingRequiredGroups.isEmpty()) {
			return new Evaluation(false, "MISSING_REQUIRED_ANSWER_GROUPS",
					List.copyOf(matchedRequiredGroups), List.copyOf(missingRequiredGroups));
		}
		List<String> matchedForbiddenGroups = new java.util.ArrayList<>();
		int forbiddenIndex = 0;
		for (JsonNode group : forbiddenAnswerGroups) {
			boolean matched = false;
			for (JsonNode term : group) {
				String normalizedTerm = normalize(term.asText());
				if (!normalizedTerm.isBlank() && normalized.contains(normalizedTerm)) {
					matched = true;
					break;
				}
			}
			if (matched) {
				matchedForbiddenGroups.add(Integer.toString(forbiddenIndex));
			}
			forbiddenIndex++;
		}
		if (!matchedForbiddenGroups.isEmpty()) {
			return new Evaluation(false, "FORBIDDEN_ANSWER_GROUP",
					List.copyOf(matchedRequiredGroups), List.copyOf(missingRequiredGroups),
					List.copyOf(matchedForbiddenGroups));
		}
		return new Evaluation(true, "ALL_REQUIRED_GROUPS_MATCHED",
				List.copyOf(matchedRequiredGroups), List.of(), List.of());
	}

	static boolean citationSupported(JsonNode question, List<String> citedDocumentIds) {
		Set<String> actual = new HashSet<>(citedDocumentIds);
		Set<String> expected = new HashSet<>();
		for (JsonNode documentId : question.path("expectedCitationDocumentIds")) {
			expected.add(documentId.asText());
		}
		if (!question.path("answerable").asBoolean()) {
			return actual.isEmpty();
		}
		return !actual.isEmpty() && actual.equals(expected);
	}

	static Summary summarize(List<QuestionResult> results) {
		int answerable = 0;
		int answerCorrect = 0;
		int noAnswer = 0;
		int refusals = 0;
		int citationSupported = 0;
		long calls = 0;
		long unknownReservations = 0;
		BigDecimal actualCost = BigDecimal.ZERO;
		BigDecimal unknownReservedCost = BigDecimal.ZERO;
		for (QuestionResult result : results) {
			if (result.answerable()) {
				answerable++;
				if (result.answerCorrect()) {
					answerCorrect++;
				}
			}
			else {
				noAnswer++;
				if (result.refused()) {
					refusals++;
				}
			}
			if (result.citationSupported()) {
				citationSupported++;
			}
			calls += result.calls();
			unknownReservations += result.unknownReservations();
			actualCost = actualCost.add(result.actualCostUsd());
			unknownReservedCost = unknownReservedCost.add(result.unknownReservedCostUsd());
		}
		return new Summary(results.size(), answerable, answerCorrect, noAnswer, refusals,
				citationSupported, calls, actualCost, unknownReservedCost, unknownReservations);
	}

	static String normalize(String value) {
		return value.strip()
			.replaceAll("\\s+", " ")
			.replace('–', '-')
			.toLowerCase(Locale.ROOT);
	}

	record QuestionResult(String id, boolean answerable, boolean answerCorrect, boolean refused,
			boolean citationSupported, long calls, BigDecimal actualCostUsd,
			BigDecimal unknownReservedCostUsd, long unknownReservations, long latencyMs) {
	}

	record Evaluation(boolean correct, String reason, List<Integer> matchedRequiredGroups,
			List<Integer> missingRequiredGroups, List<String> matchedForbiddenGroups) {

		Evaluation(boolean correct, String reason, List<Integer> matchedRequiredGroups,
				List<Integer> missingRequiredGroups) {
			this(correct, reason, matchedRequiredGroups, missingRequiredGroups, List.of());
		}
	}

	record Summary(int total, int answerable, int answerCorrect, int noAnswer, int refusals,
			int citationSupported, long calls, BigDecimal actualCostUsd,
			BigDecimal unknownReservedCostUsd, long unknownReservations) {

		BigDecimal committedCostUsd() {
			return actualCostUsd.add(unknownReservedCostUsd);
		}

		double answerAccuracy() {
			return answerable == 0 ? 0 : (double) answerCorrect / answerable;
		}

		double refusalRate() {
			return noAnswer == 0 ? 0 : (double) refusals / noAnswer;
		}

		double citationSupportRate() {
			return total == 0 ? 0 : (double) citationSupported / total;
		}
	}
}
