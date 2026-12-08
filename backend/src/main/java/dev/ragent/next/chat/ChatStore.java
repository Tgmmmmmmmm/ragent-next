package dev.ragent.next.chat;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class ChatStore {

	private final ChatProperties properties;
	private final Clock clock;
	private final Object lock = new Object();
	private final Map<UUID, ConversationState> conversations = new HashMap<>();
	private int globalTurnCount;
	private int globalRunCount;

	public ChatStore(ChatProperties properties, Clock clock) {
		this.properties = properties;
		this.clock = clock;
	}

	public AcceptedRun accept(UUID conversationId, UUID runId, boolean newConversation, String message) {
		synchronized (lock) {
			Instant now = clock.instant();
			cleanupExpiredLocked(now);
			ConversationState conversation = conversations.get(conversationId);
			if (conversation != null && expired(conversation, now)) {
				removeConversationLocked(conversationId);
				conversation = null;
			}

			RunState existing = conversation == null ? null : conversation.runs.get(runId);
			if (existing != null) {
				if (existing.message.equals(message) && existing.newConversation == newConversation) {
					throw ChatApiException.duplicateRun(runId, existing.status);
				}
				throw ChatApiException.idempotencyConflict(runId, existing.status);
			}

			if (conversation == null) {
				if (!newConversation) {
					throw ChatApiException.notFound(runId);
				}
				if (conversations.size() >= properties.maxConversations()) {
					throw ChatApiException.capacity("The local conversation limit is exhausted.", runId);
				}
			}
			else {
				if (newConversation) {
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
				int projectedHistory = conversation.historyCodePoints
						+ message.codePointCount(0, message.length())
						+ properties.maxOutputCodePoints();
				if (projectedHistory > properties.maxHistoryCodePoints()) {
					throw ChatApiException.conflict("history_limit",
							"This conversation has reached its successful history text limit.", runId, null);
				}
			}

			if (globalRunCount >= properties.maxGlobalRuns()) {
				throw ChatApiException.capacity("The global Run limit is exhausted.", runId);
			}
			if (globalTurnCount >= properties.maxGlobalTurns()) {
				throw ChatApiException.capacity("The global successful turn limit is exhausted.", runId);
			}

			boolean createdConversation = conversation == null;
			if (createdConversation) {
				conversation = new ConversationState(conversationId, now);
				conversations.put(conversationId, conversation);
			}
			Instant previousActivity = conversation.lastActivity;
			RunState run = new RunState(runId, message, newConversation, now);
			conversation.runs.put(runId, run);
			conversation.activeRunId = runId;
			conversation.latestRunId = runId;
			conversation.lastActivity = now;
			globalRunCount++;

			return new AcceptedRun(conversationId, runId, message, List.copyOf(conversation.history), now,
					createdConversation, previousActivity, run.arbiter);
		}
	}

	public void rollback(AcceptedRun acceptedRun) {
		synchronized (lock) {
			ConversationState conversation = conversations.get(acceptedRun.conversationId());
			if (conversation == null) {
				return;
			}
			RunState run = conversation.runs.remove(acceptedRun.runId());
			if (run == null) {
				return;
			}
			globalRunCount = Math.max(0, globalRunCount - 1);
			if (acceptedRun.conversationCreated() && conversation.runs.isEmpty() && conversation.history.isEmpty()) {
				conversations.remove(acceptedRun.conversationId());
				return;
			}
			if (acceptedRun.runId().equals(conversation.activeRunId)) {
				conversation.activeRunId = null;
			}
			if (acceptedRun.runId().equals(conversation.latestRunId)) {
				conversation.latestRunId = conversation.runs.keySet().stream().reduce((first, second) -> second)
					.orElse(null);
			}
			conversation.lastActivity = acceptedRun.previousActivity();
		}
	}

	public boolean succeed(AcceptedRun acceptedRun, String assistantMessage) {
		synchronized (lock) {
			RunState run = runningRun(acceptedRun);
			if (run == null) {
				return false;
			}
			ConversationState conversation = conversations.get(acceptedRun.conversationId());
			conversation.history.add(new TurnRecord(acceptedRun.message(), assistantMessage));
			conversation.historyCodePoints += acceptedRun.message().codePointCount(0, acceptedRun.message().length())
					+ assistantMessage.codePointCount(0, assistantMessage.length());
			run.status = RunStatus.SUCCEEDED;
			run.endedAt = clock.instant();
			conversation.lastActivity = run.endedAt;
			globalTurnCount++;
			return true;
		}
	}

	public boolean fail(AcceptedRun acceptedRun, String failureCode) {
		synchronized (lock) {
			RunState run = runningRun(acceptedRun);
			if (run == null) {
				return false;
			}
			run.status = RunStatus.FAILED;
			run.failureCode = failureCode;
			run.endedAt = clock.instant();
			conversations.get(acceptedRun.conversationId()).lastActivity = run.endedAt;
			return true;
		}
	}

	public Optional<RunStatus> cancel(UUID conversationId, UUID runId) {
		RunState located;
		synchronized (lock) {
			located = findRun(conversationId, runId);
		}
		if (located == null) {
			return Optional.empty();
		}
		Optional<RunStatus> terminal;
		boolean interrupted = false;
		synchronized (located.arbiter) {
			interrupted = located.arbiter.awaitSendComplete();
			synchronized (lock) {
				RunState run = findRun(conversationId, runId);
				if (run == null) {
					terminal = Optional.empty();
				}
				else if (run.status == RunStatus.RUNNING) {
					run.status = RunStatus.CANCELLED;
					run.failureCode = "client_cancelled";
					run.endedAt = clock.instant();
					conversations.get(conversationId).lastActivity = run.endedAt;
					terminal = Optional.of(run.status);
				}
				else {
					terminal = Optional.of(run.status);
				}
			}
		}
		if (interrupted) {
			Thread.currentThread().interrupt();
		}
		return terminal;
	}

	public boolean cancelForDisconnect(AcceptedRun acceptedRun) {
		boolean canceled = false;
		boolean interrupted = false;
		synchronized (acceptedRun.arbiter()) {
			interrupted = acceptedRun.arbiter().awaitSendComplete();
			synchronized (lock) {
				RunState run = runningRun(acceptedRun);
				if (run == null) {
					canceled = false;
				}
				else {
					run.status = RunStatus.CANCELLED;
					run.failureCode = "client_disconnected";
					run.endedAt = clock.instant();
					conversations.get(acceptedRun.conversationId()).lastActivity = run.endedAt;
					canceled = true;
				}
			}
		}
		if (interrupted) {
			Thread.currentThread().interrupt();
		}
		return canceled;
	}

	public boolean isRunning(UUID conversationId, UUID runId) {
		synchronized (lock) {
			RunState run = findRun(conversationId, runId);
			return run != null && run.status == RunStatus.RUNNING;
		}
	}

	public void workerExited(UUID conversationId, UUID runId) {
		synchronized (lock) {
			ConversationState conversation = conversations.get(conversationId);
			if (conversation != null && runId.equals(conversation.activeRunId)) {
				conversation.activeRunId = null;
			}
		}
	}

	@Scheduled(fixedDelayString = "${app.chat.cleanup-interval:60s}")
	public void cleanupExpired() {
		synchronized (lock) {
			cleanupExpiredLocked(clock.instant());
		}
	}

	public Optional<RunStatus> status(UUID conversationId, UUID runId) {
		synchronized (lock) {
			RunState run = findRun(conversationId, runId);
			return run == null ? Optional.empty() : Optional.of(run.status);
		}
	}

	public Optional<RunTerminal> terminal(UUID conversationId, UUID runId) {
		synchronized (lock) {
			RunState run = findRun(conversationId, runId);
			return run == null || run.status == RunStatus.RUNNING ? Optional.empty()
					: Optional.of(new RunTerminal(run.status, run.failureCode));
		}
	}

	public Optional<List<TurnRecord>> history(UUID conversationId) {
		synchronized (lock) {
			ConversationState conversation = conversations.get(conversationId);
			if (conversation == null) {
				return Optional.empty();
			}
			return Optional.of(List.copyOf(conversation.history));
		}
	}

	int conversationCount() {
		synchronized (lock) {
			return conversations.size();
		}
	}

	boolean hasActiveExecution(UUID conversationId) {
		synchronized (lock) {
			ConversationState conversation = conversations.get(conversationId);
			return conversation != null && conversation.activeRunId != null;
		}
	}

	private RunState runningRun(AcceptedRun acceptedRun) {
		RunState run = findRun(acceptedRun.conversationId(), acceptedRun.runId());
		return run != null && run.status == RunStatus.RUNNING ? run : null;
	}

	private RunState findRun(UUID conversationId, UUID runId) {
		ConversationState conversation = conversations.get(conversationId);
		return conversation == null ? null : conversation.runs.get(runId);
	}

	private void cleanupExpiredLocked(Instant now) {
		List<UUID> expired = new ArrayList<>();
		for (Map.Entry<UUID, ConversationState> entry : conversations.entrySet()) {
			if (expired(entry.getValue(), now)) {
				expired.add(entry.getKey());
			}
		}
		expired.forEach(this::removeConversationLocked);
	}

	private boolean expired(ConversationState conversation, Instant now) {
		return conversation.activeRunId == null
				&& !now.isBefore(conversation.lastActivity.plus(properties.idleTtl()));
	}

	private void removeConversationLocked(UUID conversationId) {
		ConversationState removed = conversations.remove(conversationId);
		if (removed != null) {
			globalRunCount -= removed.runs.size();
			globalTurnCount -= removed.history.size();
		}
	}

	public record TurnRecord(String userMessage, String assistantMessage) {
	}

	public record AcceptedRun(UUID conversationId, UUID runId, String message, List<TurnRecord> history,
			Instant startedAt, boolean conversationCreated, Instant previousActivity, RunArbiter arbiter) {
	}

	public record RunTerminal(RunStatus status, String failureCode) {
	}

	public static final class RunArbiter {

		private boolean sending;
		private Thread sendingThread;

		private RunArbiter() {
		}

		boolean awaitSendComplete() {
			boolean interrupted = false;
			while (sending && sendingThread != Thread.currentThread()) {
				try {
					wait();
				}
				catch (InterruptedException exception) {
					interrupted = true;
				}
			}
			return interrupted;
		}

		void beginSend() {
			if (sending) {
				throw new IllegalStateException("A Run event send is already in flight");
			}
			sending = true;
			sendingThread = Thread.currentThread();
		}

		void finishSend() {
			sending = false;
			sendingThread = null;
			notifyAll();
		}

	}

	private static final class ConversationState {

		private final UUID id;
		private final List<TurnRecord> history = new ArrayList<>();
		private final Map<UUID, RunState> runs = new LinkedHashMap<>();
		private int historyCodePoints;
		private Instant lastActivity;
		private UUID activeRunId;
		private UUID latestRunId;

		private ConversationState(UUID id, Instant lastActivity) {
			this.id = id;
			this.lastActivity = lastActivity;
		}

	}

	private static final class RunState {

		private final UUID id;
		private final String message;
		private final boolean newConversation;
		private final Instant startedAt;
		private final RunArbiter arbiter = new RunArbiter();
		private RunStatus status = RunStatus.RUNNING;
		private Instant endedAt;
		private String failureCode;

		private RunState(UUID id, String message, boolean newConversation, Instant startedAt) {
			this.id = id;
			this.message = message;
			this.newConversation = newConversation;
			this.startedAt = startedAt;
		}

	}

}
