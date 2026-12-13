package dev.ragent.next.chat;

import java.util.UUID;

public record ConversationCreateRequest(String purpose, UUID knowledgeBaseId) {
}
