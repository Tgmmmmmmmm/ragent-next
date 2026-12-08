package dev.ragent.next.chat;

import java.util.UUID;

public record ChatCancelResponse(UUID conversationId, UUID runId, RunStatus status) {
}
