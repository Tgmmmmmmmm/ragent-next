package dev.ragent.next.chat;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
public class FakeChatService {

	private final ChatProperties properties;
	private final DeterministicFakeResponder responder;
	private final AsyncTaskExecutor executor;
	private final ChatCapacityLimiter capacity;
	private final ChatStore store;
	private final Clock clock;
	private final Map<RunKey, ChatExecutionTask> executions = new ConcurrentHashMap<>();

	public FakeChatService(ChatProperties properties, DeterministicFakeResponder responder,
			@Qualifier("fakeChatExecutor") AsyncTaskExecutor executor, ChatCapacityLimiter capacity, ChatStore store,
			Clock clock) {
		this.properties = properties;
		this.responder = responder;
		this.executor = executor;
		this.capacity = capacity;
		this.store = store;
		this.clock = clock;
	}

	public SseEmitter start(ChatRequest request) {
		String message = normalize(request.message());
		ChatStore.AcceptedRun acceptedRun = store.accept(request.conversationId(), request.runId(),
				request.startsConversation(), message);
		if (!capacity.tryAcquire(properties.maxConcurrent())) {
			store.rollback(acceptedRun);
			throw ChatApiException.capacity("The local Fake chat execution capacity is exhausted.", request.runId());
		}

		ChatExecutionTask execution = null;
		try {
			SseEmitter emitter = new SseEmitter(properties.emissionTimeout().toMillis());
			RunKey runKey = new RunKey(acceptedRun.conversationId(), acceptedRun.runId());
			AtomicReference<ChatExecutionTask> executionReference = new AtomicReference<>();
			AtomicBoolean streamEntered = new AtomicBoolean();
			ChatExecutionTask task = new ChatExecutionTask(
					() -> {
						streamEntered.set(true);
						stream(acceptedRun, emitter);
					},
					() -> {
						ChatExecutionTask activeTask = executionReference.get();
						if (activeTask != null) {
							executions.remove(runKey, activeTask);
						}
						store.workerExited(acceptedRun.conversationId(), acceptedRun.runId());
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
			executions.put(runKey, task);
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
			if (!store.isRunning(acceptedRun.conversationId(), acceptedRun.runId())) {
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

	public ChatCancelResponse cancel(ChatCancelRequest request) {
		Optional<RunStatus> terminal = store.cancel(request.conversationId(), request.runId());
		if (terminal.isEmpty()) {
			throw ChatApiException.runNotFound(request.runId());
		}
		if (terminal.get() == RunStatus.CANCELLED) {
			ChatExecutionTask execution = executions.get(new RunKey(request.conversationId(), request.runId()));
			if (execution != null) {
				execution.cancel();
			}
		}
		return new ChatCancelResponse(request.conversationId(), request.runId(), terminal.get());
	}

	private String normalize(String rawMessage) {
		if (rawMessage == null || rawMessage.isBlank()) {
			throw ChatApiException.badRequest("invalid_message", "Message must not be blank.");
		}
		String message = rawMessage.strip();
		int length = message.codePointCount(0, message.length());
		if (length > properties.maxInputCodePoints()) {
			throw ChatApiException.badRequest("invalid_message",
					"Message must be at most " + properties.maxInputCodePoints() + " Unicode characters.");
		}
		return message;
	}

	private void stream(ChatStore.AcceptedRun run, SseEmitter emitter) {
		Instant deadline = run.startedAt().plus(properties.deadline());
		int sequence = 1;
		boolean started = false;
		boolean succeeded = false;
		try {
			if (!sendWhileRunning(run, emitter, "started",
					Map.of("runId", run.runId(), "sequence", sequence))) {
				emitter.complete();
				return;
			}
			started = true;
			sequence++;
			if (!store.isRunning(run.conversationId(), run.runId())) {
				reportTerminal(run, emitter, sequence);
				return;
			}
			List<String> chunks = responder.chunks(run.message(), run.history());
			StringBuilder output = new StringBuilder();
			for (int index = 0; index < chunks.size(); index++) {
				if (!store.isRunning(run.conversationId(), run.runId())) {
					reportTerminal(run, emitter, sequence);
					return;
				}
				if (expired(deadline)) {
					failAndReport(run, emitter, "deadline_exceeded", sequence);
					return;
				}
				if (index > 0) {
					if (!sleep(properties.chunkDelay())) {
						if (store.isRunning(run.conversationId(), run.runId())) {
							failAndReport(run, emitter, "internal_error", sequence);
						}
						else {
							reportTerminal(run, emitter, sequence);
						}
						return;
					}
					if (expired(deadline)) {
						failAndReport(run, emitter, "deadline_exceeded", sequence);
						return;
					}
				}
				String chunk = chunks.get(index);
				if (!sendChunkIfRunning(run, emitter, sequence, chunk)) {
					reportTerminal(run, emitter, sequence);
					return;
				}
				output.append(chunk);
				sequence++;
			}
			if (!store.isRunning(run.conversationId(), run.runId())) {
				reportTerminal(run, emitter, sequence);
				return;
			}
			if (expired(deadline)) {
				failAndReport(run, emitter, "deadline_exceeded", sequence);
				return;
			}
			String answer = output.toString();
			if (answer.isEmpty()
					|| answer.codePointCount(0, answer.length()) > properties.maxOutputCodePoints()
					|| !store.succeed(run, answer)) {
				if (!store.isRunning(run.conversationId(), run.runId())) {
					reportTerminal(run, emitter, sequence);
				}
				else {
					failAndReport(run, emitter, "internal_error", sequence);
				}
				return;
			}
			succeeded = true;
			send(emitter, "done",
					Map.of("runId", run.runId(), "sequence", sequence, "chunks", chunks.size()));
			emitter.complete();
		}
		catch (IOException exception) {
			if (!succeeded) {
				store.cancelForDisconnect(run);
			}
			emitter.completeWithError(exception);
		}
		catch (RuntimeException exception) {
			if (!succeeded) {
				if (started) {
					failAndReport(run, emitter, "internal_error", sequence);
				}
				else {
					store.fail(run, "start_failed");
					emitter.completeWithError(exception);
				}
			}
		}
	}

	private boolean expired(Instant deadline) {
		return !clock.instant().isBefore(deadline);
	}

	private void failAndReport(ChatStore.AcceptedRun run, SseEmitter emitter, String code, int sequence) {
		if (!store.fail(run, code)) {
			try {
				reportTerminal(run, emitter, sequence);
			}
			catch (IOException | IllegalStateException exception) {
				emitter.completeWithError(exception);
			}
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
		Optional<ChatStore.RunTerminal> terminal = store.terminal(run.conversationId(), run.runId());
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
		synchronized (run.arbiter()) {
			if (!store.isRunning(run.conversationId(), run.runId())) {
				return false;
			}
			run.arbiter().beginSend();
		}
		try {
			send(emitter, event, data);
			return true;
		}
		finally {
			synchronized (run.arbiter()) {
				run.arbiter().finishSend();
			}
		}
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

	private record RunKey(UUID conversationId, UUID runId) {
	}

}
