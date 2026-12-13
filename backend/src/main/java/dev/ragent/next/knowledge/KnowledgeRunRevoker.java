package dev.ragent.next.knowledge;

import java.time.Instant;
import java.util.UUID;

/**
 * Revokes Chat Runs that depend on Knowledge state within the caller's
 * database transaction.
 */
public interface KnowledgeRunRevoker {

	int cancelRunningRagRuns(UUID accountId, UUID knowledgeBaseId, String failureCode, Instant now);

}
