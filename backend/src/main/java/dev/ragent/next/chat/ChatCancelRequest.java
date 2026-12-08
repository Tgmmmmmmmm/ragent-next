package dev.ragent.next.chat;

import java.util.UUID;

import jakarta.validation.constraints.NotNull;

public record ChatCancelRequest(@NotNull UUID conversationId, @NotNull UUID runId) {
}
