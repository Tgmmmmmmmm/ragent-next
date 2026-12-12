package dev.ragent.next.chat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class RagCitationPolicy {

	private static final Pattern CITATION = Pattern.compile("\\[([1-9][0-9]*)]");

	private RagCitationPolicy() {
	}

	static Result validate(String answer, List<RagEvidence> evidence) {
		String lower = answer.toLowerCase(Locale.ROOT);
		if (lower.contains("http://") || lower.contains("https://")) {
			return Result.invalid();
		}
		Map<Integer, RagEvidence> indexes = new LinkedHashMap<>();
		Matcher matcher = CITATION.matcher(answer);
		while (matcher.find()) {
			int index;
			try {
				index = Integer.parseInt(matcher.group(1));
			}
			catch (NumberFormatException exception) {
				return Result.invalid();
			}
			if (index > evidence.size()) {
				return Result.invalid();
			}
			indexes.putIfAbsent(index, evidence.get(index - 1));
		}
		if (indexes.isEmpty()) {
			if ("INSUFFICIENT_EVIDENCE".equals(answer.strip())) {
				return new Result(List.of(), true);
			}
			return Result.invalid();
		}
		List<RagCitation> cited = new ArrayList<>(indexes.size());
		for (Map.Entry<Integer, RagEvidence> entry : indexes.entrySet()) {
			cited.add(new RagCitation(entry.getKey(), entry.getValue()));
		}
		return new Result(List.copyOf(cited), false);
	}

	record Result(List<RagCitation> citations, boolean refused) {

		private static Result invalid() {
			return new Result(null, false);
		}

		boolean valid() {
			return citations != null;
		}
	}
}
