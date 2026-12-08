package dev.ragent.next.chat;

import java.util.UUID;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

public record ChatRequest(
		@NotNull UUID conversationId,
		@NotNull UUID runId,
		@NotNull Boolean newConversation,
		@NotBlank String message) {

	public boolean startsConversation() {
		return Boolean.TRUE.equals(newConversation);
	}

}
