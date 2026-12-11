package dev.ragent.next.chat;

import java.time.Instant;
import java.util.UUID;

public record ConversationView(UUID id, String title, String mode, Instant createdAt, Instant updatedAt) {
}
