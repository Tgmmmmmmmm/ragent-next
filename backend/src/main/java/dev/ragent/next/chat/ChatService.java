package dev.ragent.next.chat;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import dev.ragent.next.chat.ChatModelClient.ChatModelCall;
import dev.ragent.next.chat.ChatModelClient.ChatModelEvent;
import dev.ragent.next.chat.ChatModelClient.ChatModelRequest;
import dev.ragent.next.chat.ChatModelClient.Completed;
import dev.ragent.next.chat.ChatStore.DispatchAttempt;
import dev.ragent.next.chat.ChatModelClient.Failed;
import dev.ragent.next.chat.ChatModelClient.FailureKind;
import dev.ragent.next.chat.ChatModelClient.PreparedRequest;
import dev.ragent.next.chat.ChatModelClient.Text;
import dev.ragent.next.chat.ChatModelClient.Usage;
import dev.ragent.next.identity.AccountPrincipal;
import dev.ragent.next.lifecycle.ExecutionDrain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
public class ChatService implements ExecutionDrain {

	private static final Logger log = LoggerFactory.getLogger(ChatService.class);

	private final ChatProperties properties;
	private final ChatModelClient modelClient;
	private final AsyncTaskExecutor executor;
	private final ChatCapacityLimiter capacity;
	private final ChatStore store;
	private final SingleInstanceGuard instanceGuard;
	private final RagRetriever ragRetriever;
	private final Map<RunKey, ActiveExecution> executions = new ConcurrentHashMap<>();
	private final Object admissionLock = new Object();
	private final AtomicBoolean workerBookkeepingFailed = new AtomicBoolean();
	private boolean accepting = true;

	@Autowired
	ChatService(ChatProperties properties, ChatModelClient modelClient,
			@Qualifier("chatExecutor") AsyncTaskExecutor executor, ChatCapacityLimiter capacity, ChatStore store,
			SingleInstanceGuard instanceGuard, RagRetriever ragRetriever) {
		this.properties = properties;
		this.modelClient = modelClient;
		this.executor = executor;
		this.capacity = capacity;
		this.store = store;
		this.instanceGuard = instanceGuard;
		this.ragRetriever = ragRetriever;
	}

	ChatService(ChatProperties properties, ChatModelClient modelClient, AsyncTaskExecutor executor,
			ChatCapacityLimiter capacity, ChatStore store) {
		this(properties, modelClient, executor, capacity, store, null, null);
	}

	public SseEmitter start(AccountPrincipal account, ChatRequest request) {
		synchronized (admissionLock) {
			if (!accepting) {
				throw ChatApiException.unavailable("Chat runtime is shutting down.");
			}
			return startAdmitted(account, request);
		}
	}

	private SseEmitter startAdmitted(AccountPrincipal account, ChatRequest request) {
		ChatModelClient.DispatchProfile profile = modelClient.dispatchProfile();
		requireModeConfirmation(request, profile);
		ChatPurpose purpose = ChatPurpose.parse(request.purpose());
		UUID knowledgeBaseId = request.knowledgeBaseId();
		if (purpose == ChatPurpose.CHAT && knowledgeBaseId != null) {
			throw ChatApiException.badRequest("invalid_knowledge_base",
					"CHAT conversations cannot bind a knowledge base.");
		}
		if (purpose == ChatPurpose.RAG && ragRetriever == null) {
			throw ChatApiException.badRequest("rag_unavailable", "RAG retrieval is unavailable.");
		}
		int maxInputCodePoints = purpose == ChatPurpose.RAG
				? ragRetriever.maxQueryCodePoints() : properties.maxInputCodePoints();
		String message = normalize(request.message(), maxInputCodePoints);
		String admittedMessage = modelClient.prepareMessage(request, message);
		ChatStore.AcceptedRun acceptedRun = withExecutionPermit(
				() -> store.accept(account.id(), account.sessionVersion(), request.conversationId(),
						request.runId(), request.startsConversation(), admittedMessage,
						currentOwnership(), new ChatStore.ContextPolicy(profile.mode(),
								profile.systemPrompt(), properties.maxInputTokens(), purpose,
								knowledgeBaseId)));
		if (!capacity.tryAcquire(properties.maxConcurrent())) {
			store.rollback(acceptedRun);
			throw ChatApiException.capacity("The local chat execution capacity is exhausted.", request.runId());
		}

		ChatExecutionTask execution = null;
		try {
			SseEmitter emitter = new SseEmitter(properties.emissionTimeout().toMillis());
			RunKey runKey = new RunKey(acceptedRun.accountId(), acceptedRun.conversationId(),
					acceptedRun.runId());
			AtomicReference<ChatExecutionTask> executionReference = new AtomicReference<>();
			AtomicBoolean streamEntered = new AtomicBoolean();
			ChatExecutionTask task = new ChatExecutionTask(
					() -> {
						streamEntered.set(true);
						stream(acceptedRun, emitter);
					},
					() -> {
						try {
							store.workerExited(acceptedRun);
						}
						catch (RuntimeException exception) {
							workerBookkeepingFailed.set(true);
							log.warn("Worker exit bookkeeping failed for Run {}", acceptedRun.runId(),
									exception);
						}
						finally {
							ChatExecutionTask activeTask = executionReference.get();
							if (activeTask != null) {
								executions.remove(runKey, new ActiveExecution(activeTask, acceptedRun));
							}
						}
						if (!streamEntered.get()) {
							try {
								emitter.complete();
							}
							catch (RuntimeException exception) {
								// The HTTP request may already be completed or rejected.
							}
						}
					},
					capacity);
			execution = task;
			executionReference.set(task);
			executions.put(runKey, new ActiveExecution(task, acceptedRun));
			FutureTask<Void> future = new FutureTask<>(task, null);
			task.submitted(future);
			Runnable disconnect = () -> {
				if (store.cancelForDisconnect(acceptedRun)) {
					task.cancel();
				}
			};
			emitter.onCompletion(disconnect);
			emitter.onTimeout(disconnect);
			emitter.onError(error -> disconnect.run());
			if (!store.isRunning(acceptedRun)) {
				task.cancel();
			}
			executor.execute(future);
			return emitter;
		}
		catch (RejectedExecutionException exception) {
			if (execution != null) {
				execution.abort();
			}
			else {
				capacity.release();
			}
			store.rollback(acceptedRun);
			throw ChatApiException.executorUnavailable(request.runId());
		}
		catch (RuntimeException exception) {
			if (execution != null) {
				execution.abort();
			}
			else {
				capacity.release();
			}
			store.rollback(acceptedRun);
			throw exception;
		}
	}

	private void requireModeConfirmation(ChatRequest request,
			ChatModelClient.DispatchProfile profile) {
		String actualMode = profile.mode().name();
		if (request.confirmedMode() == null
				|| !actualMode.equals(request.confirmedMode())) {
			throw ChatApiException.badRequest("mode_confirmation_required",
					"The request must explicitly confirm the current Chat mode.");
		}
		boolean confirmed = Boolean.TRUE.equals(request.externalProviderConfirmed());
		if (profile.mode() == ChatMode.LIVE && !confirmed) {
			throw ChatApiException.badRequest("external_provider_confirmation_required",
					"Live requests require explicit confirmation for the current send.");
		}
		if (profile.mode() != ChatMode.LIVE && confirmed) {
			throw ChatApiException.badRequest("mode_confirmation_mismatch",
					"External Provider confirmation is only valid for Live mode.");
		}
	}

	public ChatCancelResponse cancel(AccountPrincipal account, ChatCancelRequest request) {
		Optional<RunStatus> terminal = store.cancel(account.id(), request.conversationId(), request.runId());
		if (terminal.isEmpty()) {
			throw ChatApiException.runNotFound(request.runId());
		}
		if (terminal.get() == RunStatus.CANCELLED) {
			ActiveExecution execution = executions.get(new RunKey(account.id(),
					request.conversationId(), request.runId()));
			if (execution != null) {
				execution.task().cancel();
			}
		}
		return new ChatCancelResponse(request.conversationId(), request.runId(), terminal.get());
	}

	@Scheduled(fixedDelayString = "${app.chat.revocation-observation-interval:200ms}")
	void observeActiveExecutions() {
		if (instanceGuard != null && !instanceGuard.isReady()) {
			executions.values().forEach(execution -> execution.task().cancel());
			return;
		}
		executions.forEach((key, active) -> {
			try {
				Optional<RunStatus> status = store.status(key.accountId(), key.conversationId(),
						key.runId());
				if (status.isEmpty() || status.get() == RunStatus.CANCELLED) {
					active.task().cancel();
				}
				else if (status.get() == RunStatus.RUNNING
						&& !store.isRunning(key.accountId(), key.conversationId(), key.runId())) {
					active.task().cancel();
				}
			}
			catch (RuntimeException exception) {
				active.task().cancel();
				log.warn("Active Run observation failed for {}; transport cancellation requested",
						key, exception);
			}
		});
	}

	private <T> T withExecutionPermit(Supplier<T> operation) {
		return instanceGuard == null ? operation.get() : instanceGuard.withExecutionPermit(operation);
	}

	private ChatStore.InstanceOwnership currentOwnership() {
		return instanceGuard == null
				? new ChatStore.InstanceOwnership(ChatStore.UNBOUND_INSTANCE_ID, false)
				: new ChatStore.InstanceOwnership(instanceGuard.instanceId(),
						instanceGuard.persistentOwnershipRequired());
	}

	@Override
	public boolean shutdownAndAwait(long deadlineNanos) {
		synchronized (admissionLock) {
			accepting = false;
		}
		while (!executions.isEmpty() && System.nanoTime() < deadlineNanos) {
			executions.forEach((key, active) -> {
				try {
					store.cancelForRuntimeShutdown(active.run());
				}
				catch (RuntimeException exception) {
					workerBookkeepingFailed.set(true);
					log.warn("Runtime shutdown could not cancel Run {}", key.runId(), exception);
				}
				active.task().cancel();
			});
			long remainingNanos = deadlineNanos - System.nanoTime();
			if (remainingNanos <= 0
					|| !sleep(Duration.ofNanos(Math.min(remainingNanos, Duration.ofMillis(25).toNanos())))) {
				break;
			}
		}
		boolean drained = executions.isEmpty() && !workerBookkeepingFailed.get();
		if (drained && instanceGuard != null && instanceGuard.persistentOwnershipRequired()
				&& System.nanoTime() < deadlineNanos) {
			try {
				drained = !store.hasUnfinishedRuns(instanceGuard.instanceId());
			}
			catch (RuntimeException exception) {
				log.warn("Runtime shutdown could not verify worker exit bookkeeping", exception);
				drained = false;
			}
		}
		else if (drained && System.nanoTime() >= deadlineNanos) {
			drained = false;
		}
		if (!drained) {
			log.warn("Runtime shutdown did not confirm all executions and bookkeeping stopped");
		}
		return drained;
	}

	private String normalize(String rawMessage, int maxInputCodePoints) {
		if (rawMessage == null || rawMessage.isBlank()) {
			throw ChatApiException.badRequest("invalid_message", "Message must not be blank.");
		}
		String message = rawMessage.strip();
		int length = message.codePointCount(0, message.length());
		if (length > maxInputCodePoints) {
			throw ChatApiException.badRequest("invalid_message",
					"Message must be at most " + maxInputCodePoints + " Unicode characters.");
		}
		return message;
	}

	private void stream(ChatStore.AcceptedRun run, SseEmitter emitter) {
		long deadlineNanos = System.nanoTime() + properties.deadline().toNanos();
		int sequence = 1;
		boolean started = false;
		boolean succeeded = false;
		ChatModelCall call = null;
		ChunkWriter chunks = null;
		DispatchAttempt attempt = null;
		try {
			if (!sendWhileRunning(run, emitter, "started",
					Map.of("runId", run.runId(), "sequence", sequence))) {
				emitter.complete();
				return;
			}
			started = true;
			sequence++;
			if (!store.isRunning(run)) {
				reportTerminal(run, emitter, sequence);
				return;
			}
			Duration remaining = remaining(deadlineNanos);
			if (remaining.isZero() || remaining.isNegative()) {
				failAndReport(run, emitter, "deadline_exceeded", sequence);
				return;
			}
			List<RagEvidence> evidence = List.of();
			if (run.purpose() == ChatPurpose.RAG) {
				try {
					evidence = ragRetriever.retrieve(run.accountId(), run.knowledgeBaseId(),
							run.message(), 5, remaining(deadlineNanos));
				}
				catch (ChatApiException exception) {
					failAndReport(run, emitter, "retrieval_failed", sequence);
					return;
				}
				catch (RuntimeException exception) {
					log.warn("Knowledge retrieval failed for Run {}", run.runId(), exception);
					failAndReport(run, emitter, "retrieval_failed", sequence);
					return;
				}
				if (evidence.isEmpty()) {
					streamProgramRefusal(run, emitter, sequence, deadlineNanos);
					return;
				}
			}
			ChatModelRequest modelRequest = new ChatModelRequest(run.message(), run.history(),
					evidence);
			PreparedRequest preparedRequest;
			try {
				preparedRequest = withExecutionPermit(
						() -> modelClient.prepare(modelRequest, properties.maxInputTokens()));
			}
			catch (ChatApiException exception) {
				failAndReport(run, emitter, exception.code(), sequence);
				return;
			}
			catch (RuntimeException exception) {
				log.warn("Provider request preparation failed for Run {}", run.runId(), exception);
				failAndReport(run, emitter, "request_preparation_failed", sequence);
				return;
			}
			try {
				attempt = withExecutionPermit(
						() -> store.prepareAttempt(run, preparedRequest,
								modelClient.dispatchProfile()));
			}
			catch (ChatApiException exception) {
				failAndReport(run, emitter, exception.code(), sequence);
				return;
			}
			catch (RuntimeException exception) {
				log.warn("Dispatch admission failed for Run {}", run.runId(), exception);
				failAndReport(run, emitter, "dispatch_admission_failed", sequence);
				return;
			}
			// T2 is committed. A later cancel may race the physical call, but the
			// Attempt remains conservatively possible-dispatch in every case.
			try {
				Duration dispatchTimeout = remaining;
				call = withExecutionPermit(
						() -> modelClient.start(preparedRequest, dispatchTimeout));
			}
			catch (ChatApiException exception) {
				settleUnknownUnlessCompleted(attempt);
				failAndReport(run, emitter, exception.code(), sequence);
				return;
			}
			store.dispatchStarted(attempt);
			chunks = new ChunkWriter(run, emitter, deadlineNanos);
			while (true) {
				if (!store.isRunning(run)) {
					closeAndAwait(call);
					settleUnknownUnlessCompleted(attempt);
					reportTerminal(run, emitter, sequence);
					return;
				}
				remaining = remaining(deadlineNanos);
				if (remaining.isZero() || remaining.isNegative()) {
					closeAndAwait(call);
					settleUnknownUnlessCompleted(attempt);
					failAndReport(run, emitter, "deadline_exceeded", sequence);
					return;
				}
				ChatModelEvent event = call.next(remaining);
				if (event == null) {
					closeAndAwait(call);
					settleUnknownUnlessCompleted(attempt);
					failAndReport(run, emitter, "deadline_exceeded", sequence);
					return;
				}
				if (event instanceof Text text) {
					if (!chunks.append(text.value())) {
						closeAndAwait(call);
						settleUnknownUnlessCompleted(attempt);
						if (store.isRunning(run)) {
							failAndReport(run, emitter, "provider_failed", chunks.sequence());
						}
						else {
							reportTerminal(run, emitter, chunks.sequence());
						}
						return;
					}
					sequence = chunks.sequence();
					continue;
				}
				if (event instanceof Completed completed) {
					AttemptSettlement settlement;
					try {
						settlement = store.settleCompleted(attempt, completed.usage());
					}
					catch (RuntimeException exception) {
						closeAndAwait(call);
						settleUnknownUnlessCompleted(attempt);
						failAndReport(run, emitter, "cost_settlement_failed", chunks.sequence());
						return;
					}
					if (settlement == AttemptSettlement.OUTSIDE_RESERVATION) {
						closeAndAwait(call);
						failAndReport(run, emitter, "budget_anomaly", chunks.sequence());
						return;
					}
					if (!store.isRunning(run)) {
						closeAndAwait(call);
						reportTerminal(run, emitter, sequence);
						return;
					}
					if (!chunks.finish()) {
						closeAndAwait(call);
						if (store.isRunning(run)) {
							failAndReport(run, emitter, "provider_failed", chunks.sequence());
						}
						else {
							reportTerminal(run, emitter, chunks.sequence());
						}
						return;
					}
					String answer = chunks.output();
					RagCitationPolicy.Result citations = run.purpose() == ChatPurpose.RAG
							? RagCitationPolicy.validate(answer, evidence)
							: new RagCitationPolicy.Result(List.of(), true);
					if (answer.isEmpty()
							|| answer.codePointCount(0, answer.length()) > properties.maxOutputCodePoints()
							|| chunks.count() > maxDownstreamChunks()
							|| !citations.valid()
							|| !store.succeed(run, answer, citations.citations(), evidence)) {
						closeAndAwait(call);
						if (!store.isRunning(run)) {
							reportTerminal(run, emitter, chunks.sequence());
						}
						else {
							failAndReport(run, emitter,
									run.purpose() == ChatPurpose.RAG && !citations.valid()
											? "invalid_citation" : "provider_failed",
									chunks.sequence());
						}
						return;
					}
					succeeded = true;
					send(emitter, "done", doneData(run, chunks.sequence(), chunks.count(),
							completed.usage(), citations.citations()));
					emitter.complete();
					closeAndAwait(call);
					return;
				}
				if (event instanceof Failed failed) {
					settleProviderFailure(attempt, failed.kind());
					closeAndAwait(call);
					failAndReport(run, emitter, failureCode(failed.kind()), chunks.sequence());
					return;
				}
				throw new IllegalStateException("Unknown model event");
			}
		}
		catch (DeadlineExceededException exception) {
			closeAndAwait(call);
			settleUnknownUnlessCompleted(attempt);
			failAndReport(run, emitter, "deadline_exceeded", chunks == null ? sequence : chunks.sequence());
		}
		catch (InterruptedException exception) {
			Thread.interrupted();
			closeAndAwait(call);
			settleUnknownUnlessCompleted(attempt);
			int currentSequence = chunks == null ? sequence : chunks.sequence();
			if (!succeeded) {
				if (store.isRunning(run)) {
					failAndReport(run, emitter, "internal_error", currentSequence);
				}
				else {
					reportTerminalSafely(run, emitter, currentSequence);
				}
			}
		}
		catch (IOException exception) {
			closeAndAwait(call);
			settleUnknownUnlessCompleted(attempt);
			if (!succeeded) {
				store.cancelForDisconnect(run);
			}
			emitter.completeWithError(exception);
		}
		catch (RuntimeException exception) {
			closeAndAwait(call);
			settleUnknownUnlessCompleted(attempt);
			if (!succeeded) {
				int currentSequence = chunks == null ? sequence : chunks.sequence();
				if (started) {
					failAndReport(run, emitter, "provider_failed", currentSequence);
				}
				else {
					store.fail(run, "start_failed");
					emitter.completeWithError(exception);
				}
			}
		}
	}

	private void streamProgramRefusal(ChatStore.AcceptedRun run, SseEmitter emitter, int sequence,
			long deadlineNanos) throws IOException {
		String refusal = "INSUFFICIENT_EVIDENCE: The selected knowledge base does not contain "
				+ "enough relevant evidence.";
		ChunkWriter chunks = new ChunkWriter(run, emitter, deadlineNanos);
		if (!chunks.append(refusal) || !chunks.finish()
				|| !store.succeed(run, refusal, List.of(), List.of())) {
			failAndReport(run, emitter, "provider_failed", chunks.sequence());
			return;
		}
		send(emitter, "done", doneData(run, chunks.sequence(), chunks.count(), Usage.unknown(),
				List.of()));
		emitter.complete();
	}

	private Map<String, Object> doneData(ChatStore.AcceptedRun run, int sequence, int chunks,
			Usage usage, List<RagCitation> citations) {
		Map<String, Object> data = new LinkedHashMap<>();
		data.put("runId", run.runId());
		data.put("sequence", sequence);
		data.put("chunks", chunks);
		data.put("usage", usageData(usage));
		data.put("citations", citationData(citations));
		return data;
	}

	private List<Map<String, Object>> citationData(List<RagCitation> citations) {
		List<Map<String, Object>> data = new java.util.ArrayList<>(citations.size());
		for (RagCitation citation : citations) {
			RagEvidence evidence = citation.evidence();
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("index", citation.index());
			item.put("documentId", evidence.documentId());
			item.put("versionId", evidence.versionId());
			item.put("chunkId", evidence.chunkId());
			item.put("filename", evidence.filename());
			item.put("startOffset", evidence.startOffset());
			item.put("endOffset", evidence.endOffset());
			data.add(item);
		}
		return List.copyOf(data);
	}

	private Map<String, Object> usageData(Usage usage) {
		Map<String, Object> data = new LinkedHashMap<>();
		data.put("known", usage.known());
		if (usage.inputTokens() != null) {
			data.put("inputTokens", usage.inputTokens());
		}
		if (usage.outputTokens() != null) {
			data.put("outputTokens", usage.outputTokens());
		}
		return data;
	}

	private String failureCode(FailureKind kind) {
		return switch (kind) {
			case REJECTED -> "provider_rejected";
			case USAGE_ANOMALY -> "provider_usage_anomaly";
			case UNKNOWN -> "provider_unknown";
			case FAILED -> "provider_failed";
		};
	}

	private void settleProviderFailure(DispatchAttempt attempt, FailureKind kind) {
		if (attempt == null) {
			return;
		}
		ProviderResult result = switch (kind) {
			case REJECTED -> ProviderResult.REJECTED;
			case USAGE_ANOMALY -> ProviderResult.USAGE_ANOMALY;
			case UNKNOWN -> ProviderResult.UNKNOWN;
			case FAILED -> ProviderResult.FAILED;
		};
		try {
			store.settleProviderResult(attempt, result, failureCode(kind));
		}
		catch (RuntimeException exception) {
			log.warn("Provider-result settlement failed for Attempt {}", attempt.id(), exception);
		}
	}

	private void settleUnknownUnlessCompleted(DispatchAttempt attempt) {
		if (attempt == null) {
			return;
		}
		try {
			store.settleProviderResult(attempt, ProviderResult.UNKNOWN, "result_unknown");
		}
		catch (RuntimeException exception) {
			log.warn("Unknown-result settlement failed for Attempt {}", attempt.id(), exception);
		}
	}

	private Duration remaining(long deadlineNanos) {
		long remaining = deadlineNanos - System.nanoTime();
		return remaining <= 0 ? Duration.ZERO : Duration.ofNanos(remaining);
	}

	private int maxDownstreamChunks() {
		return properties.maxOutputCodePoints() / properties.chunkCodePoints() + 1;
	}

	private void closeAndAwait(ChatModelCall call) {
		if (call == null) {
			return;
		}
		boolean interrupted = false;
		Thread.interrupted();
		call.close();
		while (true) {
			try {
				call.awaitTransportExit();
				break;
			}
			catch (InterruptedException exception) {
				interrupted = true;
			}
		}
		if (interrupted) {
			Thread.currentThread().interrupt();
		}
	}

	private void reportTerminalSafely(ChatStore.AcceptedRun run, SseEmitter emitter, int sequence) {
		try {
			reportTerminal(run, emitter, sequence);
		}
		catch (IOException exception) {
			emitter.completeWithError(exception);
		}
	}

	private void failAndReport(ChatStore.AcceptedRun run, SseEmitter emitter, String code, int sequence) {
		if (!store.fail(run, code)) {
			reportTerminalSafely(run, emitter, sequence);
			return;
		}
		try {
			send(emitter, "error", Map.of("runId", run.runId(), "sequence", sequence, "code", code));
			emitter.complete();
		}
		catch (IOException | IllegalStateException exception) {
			emitter.completeWithError(exception);
		}
	}

	private void reportTerminal(ChatStore.AcceptedRun run, SseEmitter emitter, int sequence) throws IOException {
		Optional<ChatStore.RunTerminal> terminal = store.terminal(run.accountId(), run.conversationId(),
				run.runId());
		if (terminal.isEmpty()) {
			emitter.complete();
			return;
		}
		ChatStore.RunTerminal outcome = terminal.get();
		switch (outcome.status()) {
			case CANCELLED -> send(emitter, "cancelled",
					Map.of("runId", run.runId(), "sequence", sequence));
			case FAILED -> send(emitter, "error", Map.of("runId", run.runId(), "sequence", sequence,
					"code", outcome.failureCode() == null ? "internal_error" : outcome.failureCode()));
			case SUCCEEDED -> {
				return;
			}
			case RUNNING -> throw new IllegalStateException("Running Run cannot be reported as terminal");
		}
		emitter.complete();
	}

	private void send(SseEmitter emitter, String event, Map<String, ?> data) throws IOException {
		emitter.send(SseEmitter.event().name(event).data(data, MediaType.APPLICATION_JSON));
	}

	boolean sendChunkIfRunning(ChatStore.AcceptedRun run, SseEmitter emitter, int sequence, String chunk)
			throws IOException {
		return sendWhileRunning(run, emitter, "chunk",
				Map.of("runId", run.runId(), "sequence", sequence, "text", chunk));
	}

	private boolean sendWhileRunning(ChatStore.AcceptedRun run, SseEmitter emitter, String event,
			Map<String, ?> data) throws IOException {
		if (!store.isRunning(run)) {
			return false;
		}
		send(emitter, event, data);
		return true;
	}

	private boolean sleep(Duration duration) {
		try {
			Thread.sleep(duration.toMillis());
			return true;
		}
		catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	private final class ChunkWriter {

		private final ChatStore.AcceptedRun run;
		private final SseEmitter emitter;
		private final long deadlineNanos;
		private final StringBuilder output = new StringBuilder();
		private final StringBuilder pending = new StringBuilder();
		private int sequence = 2;
		private int chunks;

		private ChunkWriter(ChatStore.AcceptedRun run, SseEmitter emitter, long deadlineNanos) {
			this.run = run;
			this.emitter = emitter;
			this.deadlineNanos = deadlineNanos;
		}

		private boolean append(String value) throws IOException {
			pending.append(value);
			output.append(value);
			if (output.codePointCount(0, output.length()) > properties.maxOutputCodePoints()) {
				return false;
			}
			if (chunks == 0 && !pending.isEmpty()) {
				if (!flushOne()) {
					return false;
				}
			}
			while (pending.codePointCount(0, pending.length()) >= properties.chunkCodePoints()) {
				if (!flushOne()) {
					return false;
				}
			}
			return true;
		}

		private boolean finish() throws IOException {
			if (deadlineExpired()) {
				throw new DeadlineExceededException();
			}
			if (pending.isEmpty()) {
				return chunks > 0;
			}
			return flushOne();
		}

		private boolean flushOne() throws IOException {
			if (!store.isRunning(run)) {
				return false;
			}
			if (deadlineExpired()) {
				throw new DeadlineExceededException();
			}
			if (chunks > 0 && !sleep(properties.chunkDelay())) {
				return false;
			}
			if (deadlineExpired()) {
				throw new DeadlineExceededException();
			}
			if (!store.isRunning(run)) {
				return false;
			}
			if (chunks >= maxDownstreamChunks()) {
				return false;
			}
			int available = pending.codePointCount(0, pending.length());
			int codePoints = Math.min(properties.chunkCodePoints(), available);
			int end = pending.offsetByCodePoints(0, codePoints);
			String chunk = pending.substring(0, end);
			pending.delete(0, end);
			if (!sendChunkIfRunning(run, emitter, sequence, chunk)) {
				return false;
			}
			sequence++;
			chunks++;
			return true;
		}

		private boolean deadlineExpired() {
			return remaining(deadlineNanos).isZero();
		}

		private int sequence() {
			return sequence;
		}

		private int count() {
			return chunks;
		}

		private String output() {
			return output.toString();
		}
	}

	private static final class DeadlineExceededException extends RuntimeException {
	}

	private record RunKey(UUID accountId, UUID conversationId, UUID runId) {
	}

	private record ActiveExecution(ChatExecutionTask task, ChatStore.AcceptedRun run) {
	}
}
