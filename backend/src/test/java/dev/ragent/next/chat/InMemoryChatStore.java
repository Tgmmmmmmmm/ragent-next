package dev.ragent.next.chat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import dev.ragent.next.chat.ChatModelClient.ChatModelRequest;
import dev.ragent.next.chat.ChatModelClient.DispatchProfile;

final class InMemoryChatStore implements ChatStore {

	private final ChatProperties properties;
	private final Object lock = new Object();
	private final Map<UUID, ConversationState> conversations = new HashMap<>();
	private final Map<UUID, DispatchAttempt> attempts = new HashMap<>();

	InMemoryChatStore(ChatProperties properties) {
		this.properties = properties;
	}

	@Override
	public AcceptedRun accept(UUID accountId, int accountVersion, UUID conversationId, UUID runId,
			boolean startsConversation, String message, InstanceOwnership ownership) {
		synchronized (lock) {
			ConversationState conversation = conversations.get(conversationId);
			if (conversation != null && !conversation.accountId.equals(accountId)) {
				throw ChatApiException.notFound(runId);
			}
			RunState existing = conversation == null ? null : conversation.runs.get(runId);
			if (existing != null) {
				if (existing.message.equals(message)) {
					throw ChatApiException.duplicateRun(runId, existing.status);
				}
				throw ChatApiException.idempotencyConflict(runId, existing.status);
			}
			if (conversation == null) {
				if (!startsConversation) {
					throw ChatApiException.notFound(runId);
				}
				conversation = new ConversationState(accountId);
				conversations.put(conversationId, conversation);
				boolean created = true;
				RunState createdRun = new RunState(message, Instant.now());
				conversation.runs.put(runId, createdRun);
				conversation.activeRunId = runId;
				return new AcceptedRun(accountId, conversationId, runId, message,
						List.copyOf(conversation.history), createdRun.startedAt, created, 0,
						ownership.instanceId(), ownership.required());
			}
			else if (startsConversation) {
				throw ChatApiException.idempotencyConflict(runId, null);
			}
			if (conversation.activeRunId != null) {
				throw ChatApiException.conflict("conversation_busy",
						"The conversation is already generating a response.", runId, RunStatus.RUNNING);
			}
			if (conversation.history.size() >= properties.maxTurnsPerConversation()) {
				throw ChatApiException.conflict("turn_limit",
						"This conversation has reached its successful turn limit.", runId, null);
			}
			if (conversation.runs.size() >= properties.maxRunsPerConversation()) {
				throw ChatApiException.conflict("run_limit",
						"This conversation has reached its Run limit.", runId, null);
			}
			RunState run = new RunState(message, Instant.now());
			conversation.runs.put(runId, run);
			conversation.activeRunId = runId;
			return new AcceptedRun(accountId, conversationId, runId, message,
					List.copyOf(conversation.history), run.startedAt, false, 0,
					ownership.instanceId(), ownership.required());
		}
	}

	@Override
	public void rollback(AcceptedRun acceptedRun) {
		synchronized (lock) {
			attempts.remove(acceptedRun.runId());
			ConversationState conversation = conversations.get(acceptedRun.conversationId());
			if (conversation == null) {
				return;
			}
			RunState run = conversation.runs.get(acceptedRun.runId());
			if (run != null && run.status == RunStatus.RUNNING) {
				conversation.runs.remove(acceptedRun.runId());
				conversation.activeRunId = null;
			}
			if (acceptedRun.conversationCreated() && conversation.runs.isEmpty()
					&& conversation.history.isEmpty()) {
				conversations.remove(acceptedRun.conversationId());
			}
		}
	}

	@Override
	public DispatchAttempt prepareAttempt(AcceptedRun acceptedRun, ChatModelRequest request,
			DispatchProfile dispatchProfile) {
		synchronized (lock) {
			RunState run = running(acceptedRun);
			if (run == null) {
				throw ChatApiException.conflict("dispatch_not_allowed",
						"The Run is no longer dispatchable.", acceptedRun.runId(), null);
			}
			if (dispatchProfile.budgeted()) {
				throw new IllegalStateException("Persistent grant dispatch requires JdbcChatStore");
			}
			DispatchAttempt existing = attempts.get(acceptedRun.runId());
			if (existing != null) {
				throw ChatApiException.conflict("attempt_already_recorded",
						"This Run already has a durable Attempt.", acceptedRun.runId(), run.status);
			}
			DispatchAttempt attempt = new DispatchAttempt(UUID.randomUUID(), acceptedRun.runId(), null,
					dispatchProfile.mode(), 0, 0, java.math.BigDecimal.ZERO,
					java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO,
					AttemptUsageState.NOT_APPLICABLE, AttemptCostState.NOT_APPLICABLE, null);
			attempts.put(acceptedRun.runId(), attempt);
			return attempt;
		}
	}

	@Override
	public void dispatchStarted(DispatchAttempt attempt) {
	}

	@Override
	public AttemptSettlement settleCompleted(DispatchAttempt attempt, ChatModelClient.Usage usage) {
		return AttemptSettlement.NOT_APPLICABLE;
	}

	@Override
	public AttemptSettlement settleProviderResult(DispatchAttempt attempt, ProviderResult result,
			String failureCode) {
		return AttemptSettlement.NOT_APPLICABLE;
	}

	@Override
	public boolean succeed(AcceptedRun acceptedRun, String assistantMessage,
			List<RagCitation> citations, List<RagEvidence> evidence) {
		synchronized (lock) {
			RunState run = running(acceptedRun);
			if (run == null) {
				return false;
			}
			ConversationState conversation = conversations.get(acceptedRun.conversationId());
			conversation.history.add(new TurnRecord(acceptedRun.message(), assistantMessage));
			run.status = RunStatus.SUCCEEDED;
			return true;
		}
	}

	@Override
	public boolean fail(AcceptedRun acceptedRun, String failureCode) {
		synchronized (lock) {
			RunState run = running(acceptedRun);
			if (run == null) {
				return false;
			}
			run.status = RunStatus.FAILED;
			run.failureCode = failureCode;
			return true;
		}
	}

	@Override
	public Optional<RunStatus> cancel(UUID accountId, UUID conversationId, UUID runId) {
		synchronized (lock) {
			ConversationState conversation = conversations.get(conversationId);
			if (conversation == null || !conversation.accountId.equals(accountId)) {
				return Optional.empty();
			}
			RunState run = conversation.runs.get(runId);
			if (run == null) {
				return Optional.empty();
			}
			if (run.status == RunStatus.RUNNING) {
				run.status = RunStatus.CANCELLED;
				run.failureCode = "client_cancelled";
			}
			return Optional.of(run.status);
		}
	}

	@Override
	public boolean cancelForDisconnect(AcceptedRun acceptedRun) {
		synchronized (lock) {
			RunState run = running(acceptedRun);
			if (run == null) {
				return false;
			}
			run.status = RunStatus.CANCELLED;
			run.failureCode = "client_disconnected";
			return true;
		}
	}

	@Override
	public boolean cancelForRuntimeShutdown(AcceptedRun acceptedRun) {
		synchronized (lock) {
			RunState run = running(acceptedRun);
			if (run == null) {
				return false;
			}
			run.status = RunStatus.CANCELLED;
			run.failureCode = "runtime_shutdown";
			return true;
		}
	}

	@Override
	public boolean isRunning(AcceptedRun acceptedRun) {
		return isRunning(acceptedRun.accountId(), acceptedRun.conversationId(), acceptedRun.runId());
	}

	@Override
	public boolean isRunning(UUID accountId, UUID conversationId, UUID runId) {
		synchronized (lock) {
			ConversationState conversation = conversations.get(conversationId);
			if (conversation == null || !conversation.accountId.equals(accountId)) {
				return false;
			}
			RunState run = conversation.runs.get(runId);
			return run != null && run.status == RunStatus.RUNNING;
		}
	}

	@Override
	public void workerExited(AcceptedRun acceptedRun) {
		synchronized (lock) {
			ConversationState conversation = conversations.get(acceptedRun.conversationId());
			if (conversation != null && acceptedRun.runId().equals(conversation.activeRunId)) {
				conversation.activeRunId = null;
			}
		}
	}

	@Override
	public Optional<RunStatus> status(UUID accountId, UUID conversationId, UUID runId) {
		synchronized (lock) {
			ConversationState conversation = conversations.get(conversationId);
			if (conversation == null || !conversation.accountId.equals(accountId)) {
				return Optional.empty();
			}
			RunState run = conversation.runs.get(runId);
			return run == null ? Optional.empty() : Optional.of(run.status);
		}
	}

	@Override
	public Optional<RunTerminal> terminal(UUID accountId, UUID conversationId, UUID runId) {
		synchronized (lock) {
			ConversationState conversation = conversations.get(conversationId);
			if (conversation == null || !conversation.accountId.equals(accountId)) {
				return Optional.empty();
			}
			RunState run = conversation.runs.get(runId);
			return run == null || run.status == RunStatus.RUNNING ? Optional.empty()
					: Optional.of(new RunTerminal(run.status, run.failureCode));
		}
	}

	@Override
	public Optional<List<TurnRecord>> history(UUID accountId, UUID conversationId) {
		synchronized (lock) {
			ConversationState conversation = conversations.get(conversationId);
			if (conversation == null || !conversation.accountId.equals(accountId)) {
				return Optional.empty();
			}
			return Optional.of(List.copyOf(conversation.history));
		}
	}

	@Override
	public boolean hasActiveExecution(UUID accountId, UUID conversationId) {
		synchronized (lock) {
			ConversationState conversation = conversations.get(conversationId);
			return conversation != null && conversation.accountId.equals(accountId)
					&& conversation.activeRunId != null;
		}
	}

	@Override
	public int conversationCount() {
		synchronized (lock) {
			return conversations.size();
		}
	}

	@Override
	public boolean hasUnfinishedRuns(UUID instanceId) {
		return false;
	}

	private RunState running(AcceptedRun acceptedRun) {
		ConversationState conversation = conversations.get(acceptedRun.conversationId());
		if (conversation == null || !conversation.accountId.equals(acceptedRun.accountId())) {
			return null;
		}
		RunState run = conversation.runs.get(acceptedRun.runId());
		return run != null && run.status == RunStatus.RUNNING ? run : null;
	}

	private static final class ConversationState {

		private final UUID accountId;
		private final List<TurnRecord> history = new ArrayList<>();
		private final Map<UUID, RunState> runs = new LinkedHashMap<>();
		private UUID activeRunId;

		private ConversationState(UUID accountId) {
			this.accountId = accountId;
		}

	}

	private static final class RunState {

		private final String message;
		private final Instant startedAt;
		private RunStatus status = RunStatus.RUNNING;
		private String failureCode;

		private RunState(String message, Instant startedAt) {
			this.message = message;
			this.startedAt = startedAt;
		}

	}

}
