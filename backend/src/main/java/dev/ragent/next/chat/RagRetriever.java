package dev.ragent.next.chat;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

public interface RagRetriever {

	List<RagEvidence> retrieve(UUID accountId, UUID knowledgeBaseId, String query, int limit,
			Duration timeout);

	int maxQueryCodePoints();
}
