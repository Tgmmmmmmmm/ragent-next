package dev.ragent.next.chat;

import java.util.UUID;

public record RunView(UUID runId, UUID conversationId, String status, String failureCode,
		String userMessage, String assistantMessage) {
}
