package dev.ragent.next.chat;

import java.time.Instant;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import dev.ragent.next.chat.ChatModelClient.ChatModelRequest;
import dev.ragent.next.chat.ChatModelClient.DispatchProfile;
import dev.ragent.next.chat.ChatModelClient.Usage;

public interface ChatStore {

	AcceptedRun accept(UUID accountId, int accountVersion, UUID conversationId, UUID runId,
			boolean startsConversation, String message);

	void rollback(AcceptedRun acceptedRun);

	DispatchAttempt prepareAttempt(AcceptedRun acceptedRun, ChatModelRequest request,
			DispatchProfile dispatchProfile);

	void dispatchStarted(DispatchAttempt attempt);

	AttemptSettlement settleCompleted(DispatchAttempt attempt, Usage usage);

	AttemptSettlement settleProviderResult(DispatchAttempt attempt, ProviderResult result,
			String failureCode);

	boolean succeed(AcceptedRun acceptedRun, String assistantMessage);

	boolean fail(AcceptedRun acceptedRun, String failureCode);

	Optional<RunStatus> cancel(UUID accountId, UUID conversationId, UUID runId);

	boolean cancelForDisconnect(AcceptedRun acceptedRun);

	boolean isRunning(AcceptedRun acceptedRun);

	boolean isRunning(UUID accountId, UUID conversationId, UUID runId);

	void workerExited(AcceptedRun acceptedRun);

	Optional<RunStatus> status(UUID accountId, UUID conversationId, UUID runId);

	Optional<RunTerminal> terminal(UUID accountId, UUID conversationId, UUID runId);

	Optional<List<TurnRecord>> history(UUID accountId, UUID conversationId);

	boolean hasActiveExecution(UUID accountId, UUID conversationId);

	int conversationCount();

	record TurnRecord(String userMessage, String assistantMessage) {
	}

	record AcceptedRun(UUID accountId, UUID conversationId, UUID runId, String message,
			List<TurnRecord> history, Instant startedAt, boolean conversationCreated,
			int accountVersion) {
	}

	record RunTerminal(RunStatus status, String failureCode) {
	}

	record DispatchAttempt(UUID id, UUID runId, UUID grantId, ChatMode mode,
			long reservedInputTokens, int reservedOutputTokens, BigDecimal reservedCostUsd,
			BigDecimal inputUsdPerToken, BigDecimal outputUsdPerToken,
			AttemptUsageState usageState, AttemptCostState costState, ProviderResult providerResult) {
	}

}
