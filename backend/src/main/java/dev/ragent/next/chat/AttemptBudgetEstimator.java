package dev.ragent.next.chat;

import java.nio.charset.StandardCharsets;
import java.util.List;

import dev.ragent.next.chat.ChatModelClient.ChatModelRequest;

final class AttemptBudgetEstimator {

	private AttemptBudgetEstimator() {
	}

	static long estimateInputTokens(String systemPrompt, ChatModelRequest request) {
		long bytes = utf8Length(systemPrompt) + utf8Length(request.message());
		List<ChatStore.TurnRecord> history = request.history();
		for (ChatStore.TurnRecord turn : history) {
			bytes += utf8Length(turn.userMessage()) + utf8Length(turn.assistantMessage());
		}
		// One provider token cannot encode fewer than one UTF-8 byte. Add protocol/message overhead.
		return bytes + ((long) history.size() * 2 + 2) * 16 + 64;
	}

	private static long utf8Length(String value) {
		return value.getBytes(StandardCharsets.UTF_8).length;
	}
}
