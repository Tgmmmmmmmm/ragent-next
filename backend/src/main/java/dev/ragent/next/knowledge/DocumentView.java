package dev.ragent.next.knowledge;

import java.time.Instant;
import java.util.UUID;

public record DocumentView(UUID id, UUID knowledgeBaseId, String filename, String status,
		UUID activeVersionId, int versionNumber, String contentType, int byteSize,
		String contentSha256, String versionStatus, String failureCode, Instant createdAt,
		Instant updatedAt) {
}
