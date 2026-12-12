package dev.ragent.next.knowledge;

import java.time.Instant;
import java.util.UUID;

public record KnowledgeBaseView(UUID id, String name, long documentCount, Instant createdAt,
		Instant updatedAt) {
}
