package dev.ragent.next.chat;

import java.util.UUID;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import tools.jackson.databind.annotation.JsonDeserialize;

public record ChatRequest(
		@NotNull UUID conversationId,
		@NotNull UUID runId,
		@NotNull Boolean newConversation,
		@NotBlank String message,
		String fixtureId,
		@NotBlank String confirmedMode,
		@NotNull
		@JsonDeserialize(using = StrictBooleanDeserializer.class)
		Boolean externalProviderConfirmed) {

	public ChatRequest(UUID conversationId, UUID runId, Boolean newConversation, String message) {
		this(conversationId, runId, newConversation, message, null, "FAKE", false);
	}

	public ChatRequest(UUID conversationId, UUID runId, Boolean newConversation, String message,
			String fixtureId) {
		this(conversationId, runId, newConversation, message, fixtureId, "FAKE", false);
	}

	public boolean startsConversation() {
		return Boolean.TRUE.equals(newConversation);
	}

}
