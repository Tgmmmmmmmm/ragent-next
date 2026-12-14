package dev.ragent.next.application;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import dev.ragent.next.chat.RagEvidence;
import dev.ragent.next.chat.RagRetriever;
import dev.ragent.next.knowledge.KnowledgeSearchHit;
import dev.ragent.next.knowledge.KnowledgeSearchRequest;
import dev.ragent.next.knowledge.KnowledgeSearchService;
import org.springframework.stereotype.Component;

@Component
public class KnowledgeRagRetriever implements RagRetriever {

	private final KnowledgeSearchService search;

	public KnowledgeRagRetriever(KnowledgeSearchService search) {
		this.search = search;
	}

	@Override
	public int maxQueryCodePoints() {
		return KnowledgeSearchService.MAX_QUERY_CODE_POINTS;
	}

	@Override
	public List<RagEvidence> retrieve(UUID accountId, UUID knowledgeBaseId, String query, int limit,
			Duration timeout) {
		return search.search(accountId, knowledgeBaseId,
				new KnowledgeSearchRequest(query, limit), timeout)
			.stream()
			.map(KnowledgeRagRetriever::evidence)
			.toList();
	}

	private static RagEvidence evidence(KnowledgeSearchHit hit) {
		return new RagEvidence(hit.documentId(), hit.versionId(), hit.chunkId(), hit.filename(),
				hit.text(), hit.startOffset(), hit.endOffset(), hit.score());
	}
}
