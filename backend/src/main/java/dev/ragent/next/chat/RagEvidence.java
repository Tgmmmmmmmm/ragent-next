package dev.ragent.next.chat;

import java.util.UUID;

public record RagEvidence(UUID documentId, UUID versionId, UUID chunkId, String filename,
		String text, int startOffset, int endOffset, double score) {
}
