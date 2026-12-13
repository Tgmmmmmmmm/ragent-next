package dev.ragent.next.application;

import java.time.Instant;
import java.util.UUID;

import dev.ragent.next.chat.ChatRunRevocationService;
import dev.ragent.next.knowledge.KnowledgeRunRevoker;
import org.springframework.stereotype.Service;

/**
 * Connects Knowledge deletion to Chat-owned Run cancellation without making
 * either domain depend on the other.
 */
@Service
public class KnowledgeRunRevocationCoordinator implements KnowledgeRunRevoker {

	private final ChatRunRevocationService runs;

	public KnowledgeRunRevocationCoordinator(ChatRunRevocationService runs) {
		this.runs = runs;
	}

	@Override
	public int cancelRunningRagRuns(UUID accountId, UUID knowledgeBaseId, String failureCode,
			Instant now) {
		return runs.cancelRunningRagRuns(accountId, knowledgeBaseId, failureCode, now);
	}

}
