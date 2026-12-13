package dev.ragent.next.chat;

import java.util.UUID;

public record TurnCitationView(int index, UUID documentId, UUID versionId, UUID chunkId,
		String filename, int startOffset, int endOffset, boolean deleted,
		boolean historicalVersion) {
}
