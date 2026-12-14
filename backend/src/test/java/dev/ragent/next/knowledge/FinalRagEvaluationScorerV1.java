package dev.ragent.next.knowledge;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import tools.jackson.databind.JsonNode;

/**
 * Frozen V1 scorer retained for historical comparison.
 */
final class FinalRagEvaluationScorerV1 {

	private static final Pattern NEGATION = Pattern.compile(
			"\\b(?:not|never|cannot|no|\\w+n['’]t|does not|is not|are not|will not)\\b",
			Pattern.CASE_INSENSITIVE);

	private FinalRagEvaluationScorerV1() {
	}

	static boolean refused(String answer) {
		String normalized = normalize(answer);
		return normalized.equals("insufficient_evidence")
				|| normalized.equals("insufficient_evidence: the selected knowledge base does not "
						+ "contain enough relevant evidence.");
	}

	static boolean answerCorrect(JsonNode question, String answer) {
		if (!question.path("answerable").asBoolean()) {
			return refused(answer);
		}
		if (refused(answer)) {
			return false;
		}
		if (NEGATION.matcher(answer).find()) {
			return false;
		}
		String normalized = normalize(answer);
		for (JsonNode group : question.path("requiredAnswerGroups")) {
			boolean matched = false;
			for (JsonNode term : group) {
				if (normalized.contains(normalize(term.asText()))) {
					matched = true;
					break;
				}
			}
			if (!matched) {
				return false;
			}
		}
		return true;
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
