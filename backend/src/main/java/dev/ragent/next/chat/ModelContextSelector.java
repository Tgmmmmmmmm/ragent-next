package dev.ragent.next.chat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class ModelContextSelector {

	private ModelContextSelector() {
	}

	static Selection select(String systemPrompt, String currentMessage,
			List<ChatStore.TurnRecord> history, int maxInputTokens) {
		long bytes = utf8Length(systemPrompt) + utf8Length(currentMessage);
		long tokens = estimateInputTokens(systemPrompt, currentMessage, List.of());
		if (tokens > maxInputTokens) {
			throw ChatApiException.conflict("context_too_large",
					"The current message and system prompt exceed the model context budget.", null, null);
		}

		List<ChatStore.TurnRecord> selected = new ArrayList<>();
		for (int index = history.size() - 1; index >= 0; index--) {
			ChatStore.TurnRecord turn = history.get(index);
			long candidateBytes = bytes + utf8Length(turn.userMessage())
					+ utf8Length(turn.assistantMessage());
			long candidateTokens = estimate(candidateBytes, 2 + (selected.size() + 1) * 2);
			if (candidateTokens > maxInputTokens) {
				break;
			}
			selected.add(turn);
			bytes = candidateBytes;
			tokens = candidateTokens;
		}
		Collections.reverse(selected);
		return new Selection(List.copyOf(selected), tokens);
	}

	static long estimateInputTokens(String systemPrompt, String currentMessage,
			List<ChatStore.TurnRecord> history) {
		long bytes = utf8Length(systemPrompt) + utf8Length(currentMessage);
		for (ChatStore.TurnRecord turn : history) {
			bytes += utf8Length(turn.userMessage()) + utf8Length(turn.assistantMessage());
		}
		return estimate(bytes, 2L + history.size() * 2);
	}

	private static long estimate(long textBytes, long messages) {
		// Conservative UTF-8 upper bound; this is not a provider tokenizer.
		return textBytes + ((long) messages * 16) + 64;
	}

	private static long utf8Length(String value) {
		return value.getBytes(StandardCharsets.UTF_8).length;
	}

	record Selection(List<ChatStore.TurnRecord> history, long estimatedInputTokens) {
	}
}
