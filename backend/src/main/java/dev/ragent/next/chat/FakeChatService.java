package dev.ragent.next.chat;

import java.io.IOException;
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

	public FakeChatService(ChatProperties properties, DeterministicFakeResponder responder,
			@Qualifier("fakeChatExecutor") AsyncTaskExecutor executor, ChatCapacityLimiter capacity) {
		this.properties = properties;
		this.responder = responder;
		this.executor = executor;
		this.capacity = capacity;
	}

	public SseEmitter start(String rawMessage) {
		String message = normalize(rawMessage);
		List<String> chunks = responder.chunks(message);
		if (!capacity.tryAcquire(properties.maxConcurrent())) {
			throw new TooManyChatStreamsException();
		}

		SseEmitter emitter = new SseEmitter(properties.emissionTimeout().toMillis());
		AtomicBoolean released = new AtomicBoolean();
		AtomicReference<Future<?>> future = new AtomicReference<>();
		Runnable release = () -> {
			if (released.compareAndSet(false, true)) {
				Future<?> task = future.get();
				if (task != null) {
					task.cancel(true);
				}
				capacity.release();
			}
		};
		emitter.onCompletion(release);
		emitter.onTimeout(release);
		emitter.onError(error -> release.run());

		try {
			future.set(executor.submit(() -> {
				try {
					stream(emitter, chunks);
				}
				finally {
					release.run();
				}
			}));
		}
		catch (RejectedExecutionException exception) {
			release.run();
			throw new IllegalStateException("Fake chat executor is unavailable", exception);
		}
		return emitter;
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

	private void stream(SseEmitter emitter, List<String> chunks) {
		Instant deadline = Instant.now().plus(properties.deadline());
		int emitted = 0;
		try {
			for (int index = 0; index < chunks.size(); index++) {
				if (Thread.currentThread().isInterrupted()) {
					return;
				}
				if (Instant.now().isAfter(deadline)) {
					sendError(emitter, "deadline_exceeded", "Fake response exceeded its execution deadline.", emitted > 0);
					emitter.complete();
					return;
				}
				if (index > 0) {
					sleep(properties.chunkDelay());
				}
				emitter.send(SseEmitter.event()
					.name("chunk")
					.data(Map.of("sequence", index + 1, "text", chunks.get(index)), MediaType.APPLICATION_JSON));
				emitted++;
			}
			emitter.send(SseEmitter.event()
				.name("done")
				.data(Map.of("chunks", chunks.size()), MediaType.APPLICATION_JSON));
			emitter.complete();
		}
		catch (IOException exception) {
			// Client disconnects are bounded by the MVC emitter lifecycle and release below.
		}
		catch (RuntimeException exception) {
			try {
				sendError(emitter, "internal_error", "Fake response could not be completed.", emitted > 0);
				emitter.complete();
			}
			catch (IOException | IllegalStateException ignored) {
				// The emitter is already closed or the client has disconnected.
			}
		}
	}

	private void sendError(SseEmitter emitter, String code, String message, boolean partial) throws IOException {
		emitter.send(SseEmitter.event()
			.name("error")
			.data(Map.of("code", code, "message", message, "partial", partial), MediaType.APPLICATION_JSON));
	}

	private void sleep(Duration duration) {
		try {
			Thread.sleep(duration.toMillis());
		}
		catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
		}
	}

}
