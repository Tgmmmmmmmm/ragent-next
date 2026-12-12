package dev.ragent.next.knowledge;

import java.util.UUID;

public record KnowledgeSearchHit(UUID documentId, String filename, UUID versionId,
		UUID chunkId, int chunkIndex, String text, int startOffset, int endOffset,
		double score) {
}
