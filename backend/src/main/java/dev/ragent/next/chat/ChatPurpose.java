package dev.ragent.next.chat;

public enum ChatPurpose {
	CHAT,
	RAG;

	static ChatPurpose parse(String value) {
		if (value == null || value.isBlank()) {
			return CHAT;
		}
		try {
			return ChatPurpose.valueOf(value.strip().toUpperCase(java.util.Locale.ROOT));
		}
		catch (IllegalArgumentException exception) {
			throw ChatApiException.badRequest("invalid_purpose",
					"Conversation purpose must be CHAT or RAG.");
		}
	}
}
