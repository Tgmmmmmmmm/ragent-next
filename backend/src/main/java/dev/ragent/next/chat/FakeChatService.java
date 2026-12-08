package dev.ragent.next.chat;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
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
	private final Clock clock;

	public FakeChatService(ChatProperties properties, DeterministicFakeResponder responder,
			@Qualifier("fakeChatExecutor") AsyncTaskExecutor executor, ChatCapacityLimiter capacity, Clock clock) {
		this.properties = properties;
		this.responder = responder;
		this.executor = executor;
		this.capacity = capacity;
		this.clock = clock;
	}

	public SseEmitter start(String rawMessage) {
		String message = normalize(rawMessage);
		List<String> chunks = responder.chunks(message);
		if (!capacity.tryAcquire(properties.maxConcurrent())) {
			throw new TooManyChatStreamsException();
		}

		SseEmitter emitter = new SseEmitter(properties.emissionTimeout().toMillis());
		AtomicBoolean released = new AtomicBoolean();
		AtomicBoolean terminalEventSent = new AtomicBoolean();
		AtomicReference<Future<?>> future = new AtomicReference<>();
		Runnable cancel = () -> release(released, future, true);
		emitter.onCompletion(() -> release(released, future, !terminalEventSent.get()));
		emitter.onTimeout(cancel);
		emitter.onError(error -> cancel.run());

		try {
			future.set(executor.submit(() -> {
				try {
					stream(emitter, chunks, terminalEventSent);
				}
				finally {
					release(released, future, false);
				}
			}));
		}
		catch (RejectedExecutionException exception) {
			cancel.run();
			throw new IllegalStateException("Fake chat executor is unavailable", exception);
		}
		return emitter;
	}

	private void release(AtomicBoolean released, AtomicReference<Future<?>> future, boolean cancelTask) {
		if (!released.compareAndSet(false, true)) {
			return;
		}
		if (cancelTask) {
			Future<?> task = future.get();
			if (task != null) {
				task.cancel(true);
			}
		}
		capacity.release();
	}

	private String normalize(String rawMessage) {
		if (rawMessage == null || rawMessage.isBlank()) {
			throw new ChatValidationException("Message must not be blank.");
		}
		String message = rawMessage.strip();
		int length = message.codePointCount(0, message.length());
		if (length > properties.maxInputCodePoints()) {
			throw new ChatValidationException(
					"Message must be at most " + properties.maxInputCodePoints() + " Unicode characters.");
		}
		return message;
	}

	private void stream(SseEmitter emitter, List<String> chunks, AtomicBoolean terminalEventSent) {
		Instant deadline = clock.instant().plus(properties.deadline());
		int emitted = 0;
		try {
			for (int index = 0; index < chunks.size(); index++) {
				if (Thread.currentThread().isInterrupted()) {
					return;
				}
				if (rejectIfExpired(emitter, deadline, emitted, terminalEventSent)) {
					return;
				}
				if (index > 0) {
					if (!sleep(properties.chunkDelay())) {
						return;
					}
					if (rejectIfExpired(emitter, deadline, emitted, terminalEventSent)) {
						return;
					}
				}
				emitter.send(SseEmitter.event()
					.name("chunk")
					.data(Map.of("sequence", index + 1, "text", chunks.get(index)), MediaType.APPLICATION_JSON));
				emitted++;
			}
			if (Thread.currentThread().isInterrupted()) {
				return;
			}
			if (rejectIfExpired(emitter, deadline, emitted, terminalEventSent)) {
				return;
			}
			emitter.send(SseEmitter.event()
				.name("done")
				.data(Map.of("chunks", chunks.size()), MediaType.APPLICATION_JSON));
			terminalEventSent.set(true);
			emitter.complete();
		}
		catch (IOException exception) {
			// Client disconnects are bounded by the MVC emitter lifecycle and release below.
		}
		catch (RuntimeException exception) {
			try {
				sendError(emitter, "internal_error", "Fake response could not be completed.", emitted > 0);
				terminalEventSent.set(true);
				emitter.complete();
			}
			catch (IOException | IllegalStateException ignored) {
				// The emitter is already closed or the client has disconnected.
			}
		}
	}

	private boolean rejectIfExpired(SseEmitter emitter, Instant deadline, int emitted,
			AtomicBoolean terminalEventSent) throws IOException {
		if (clock.instant().isBefore(deadline)) {
			return false;
		}
		sendError(emitter, "deadline_exceeded", "Fake response exceeded its execution deadline.", emitted > 0);
		terminalEventSent.set(true);
		emitter.complete();
		return true;
	}

	private void sendError(SseEmitter emitter, String code, String message, boolean partial) throws IOException {
		emitter.send(SseEmitter.event()
			.name("error")
			.data(Map.of("code", code, "message", message, "partial", partial), MediaType.APPLICATION_JSON));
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

}
