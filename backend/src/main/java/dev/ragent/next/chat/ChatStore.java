package dev.ragent.next.chat;

import java.time.Instant;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import dev.ragent.next.chat.ChatModelClient.ChatModelRequest;
import dev.ragent.next.chat.ChatModelClient.DispatchProfile;
import dev.ragent.next.chat.ChatModelClient.PreparedRequest;
import dev.ragent.next.chat.ChatModelClient.Usage;

public interface ChatStore {

	UUID UNBOUND_INSTANCE_ID = UUID.fromString("00000000-0000-0000-0000-000000000000");

	default AcceptedRun accept(UUID accountId, int accountVersion, UUID conversationId, UUID runId,
			boolean startsConversation, String message) {
		return accept(accountId, accountVersion, conversationId, runId, startsConversation, message,
				new InstanceOwnership(UNBOUND_INSTANCE_ID, false));
	}

	AcceptedRun accept(UUID accountId, int accountVersion, UUID conversationId, UUID runId,
			boolean startsConversation, String message, InstanceOwnership ownership);

	default AcceptedRun accept(UUID accountId, int accountVersion, UUID conversationId, UUID runId,
			boolean startsConversation, String message, InstanceOwnership ownership,
			ContextPolicy contextPolicy) {
		return accept(accountId, accountVersion, conversationId, runId, startsConversation, message,
				ownership);
	}

	void rollback(AcceptedRun acceptedRun);

	DispatchAttempt prepareAttempt(AcceptedRun acceptedRun, ChatModelRequest request,
			DispatchProfile dispatchProfile);

	default DispatchAttempt prepareAttempt(AcceptedRun acceptedRun, PreparedRequest request,
			DispatchProfile dispatchProfile) {
		return prepareAttempt(acceptedRun, request.request(), dispatchProfile);
	}

	void dispatchStarted(DispatchAttempt attempt);

	AttemptSettlement settleCompleted(DispatchAttempt attempt, Usage usage);

	AttemptSettlement settleProviderResult(DispatchAttempt attempt, ProviderResult result,
			String failureCode);

	default boolean succeed(AcceptedRun acceptedRun, String assistantMessage) {
		return succeed(acceptedRun, assistantMessage, List.of(), List.of());
	}

	boolean succeed(AcceptedRun acceptedRun, String assistantMessage,
			List<RagCitation> citations, List<RagEvidence> evidence);

	boolean fail(AcceptedRun acceptedRun, String failureCode);

	Optional<RunStatus> cancel(UUID accountId, UUID conversationId, UUID runId);

	boolean cancelForDisconnect(AcceptedRun acceptedRun);

	boolean cancelForRuntimeShutdown(AcceptedRun acceptedRun);

	boolean isRunning(AcceptedRun acceptedRun);

	boolean isRunning(UUID accountId, UUID conversationId, UUID runId);

	void workerExited(AcceptedRun acceptedRun);

	Optional<RunStatus> status(UUID accountId, UUID conversationId, UUID runId);

	Optional<RunTerminal> terminal(UUID accountId, UUID conversationId, UUID runId);

	Optional<List<TurnRecord>> history(UUID accountId, UUID conversationId);

	boolean hasActiveExecution(UUID accountId, UUID conversationId);

	int conversationCount();

	boolean hasUnfinishedRuns(UUID instanceId);

	record InstanceOwnership(UUID instanceId, boolean required) {
	}

	record ContextPolicy(ChatMode mode, String systemPrompt, int maxInputTokens,
			ChatPurpose purpose, UUID knowledgeBaseId) {

		ContextPolicy(ChatMode mode, String systemPrompt, int maxInputTokens) {
			this(mode, systemPrompt, maxInputTokens, ChatPurpose.CHAT, null);
		}

		static ContextPolicy unbounded() {
			return new ContextPolicy(ChatMode.FAKE, "", Integer.MAX_VALUE);
		}
	}

	record TurnRecord(String userMessage, String assistantMessage) {
	}

	record AcceptedRun(UUID accountId, UUID conversationId, UUID runId, String message,
			List<TurnRecord> history, Instant startedAt, boolean conversationCreated,
			int accountVersion, UUID instanceId, boolean ownershipRequired, ChatPurpose purpose,
			UUID knowledgeBaseId) {

		AcceptedRun(UUID accountId, UUID conversationId, UUID runId, String message,
				List<TurnRecord> history, Instant startedAt, boolean conversationCreated,
				int accountVersion, UUID instanceId, boolean ownershipRequired) {
			this(accountId, conversationId, runId, message, history, startedAt,
					conversationCreated, accountVersion, instanceId, ownershipRequired,
					ChatPurpose.CHAT, null);
		}
	}

	record RunTerminal(RunStatus status, String failureCode) {
	}

	record DispatchAttempt(UUID id, UUID runId, UUID grantId, ChatMode mode,
			long reservedInputTokens, int reservedOutputTokens, BigDecimal reservedCostUsd,
			BigDecimal inputUsdPerToken, BigDecimal outputUsdPerToken,
			AttemptUsageState usageState, AttemptCostState costState, ProviderResult providerResult) {
	}

}
