package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Timeout(15)
class FakeChatServiceTests {

	@Test
	void executorRejectionReturns503AndRollsBackTheAcceptedRun() {
		ChatProperties properties = properties();
		ChatStore store = new ChatStore(properties, Clock.fixed(Instant.parse("2026-12-08T00:00:00Z"),
				ZoneOffset.UTC));
		ChatCapacityLimiter capacity = new ChatCapacityLimiter();
		AsyncTaskExecutor executor = mock(AsyncTaskExecutor.class);
		doThrow(new RejectedExecutionException("synthetic rejection")).when(executor).execute(any(Runnable.class));
		FakeChatService service = new FakeChatService(properties, new DeterministicFakeResponder(properties),
				executor, capacity, store, Clock.systemUTC());
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();

		assertThatThrownBy(() -> service.start(
				new ChatRequest(conversationId, runId, true, "Synthetic rejected executor")))
			.isInstanceOfSatisfying(ChatApiException.class, exception -> {
				assertThat(exception.status().value()).isEqualTo(503);
				assertThat(exception.code()).isEqualTo("executor_unavailable");
			});
		assertThat(store.conversationCount()).isZero();
		assertThat(store.status(conversationId, runId)).isEmpty();
		assertThat(capacity.tryAcquire(properties.maxConcurrent())).isTrue();
		capacity.release();
	}

	@Test
	void cancelDoesNotWaitForInFlightChunkAndTerminalRejectsNewOutput() throws Exception {
		ChatProperties properties = properties();
		ChatStore store = store(properties);
		ChatStore.AcceptedRun run = store.accept(UUID.randomUUID(), UUID.randomUUID(), true,
				"Synthetic in-flight chunk");
		FakeChatService service = service(properties, store);
		SseEmitter emitter = mock(SseEmitter.class);
		CountDownLatch sendEntered = new CountDownLatch(1);
		CountDownLatch releaseSend = new CountDownLatch(1);
		doAnswer(invocation -> {
			sendEntered.countDown();
			assertThat(releaseSend.await(2, TimeUnit.SECONDS)).isTrue();
			return null;
		}).when(emitter).send(any(SseEmitter.SseEventBuilder.class));
		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			Future<Boolean> chunk = executor.submit(
					() -> service.sendChunkIfRunning(run, emitter, 2, "Synthetic chunk"));
			assertThat(sendEntered.await(2, TimeUnit.SECONDS)).isTrue();

			Future<Optional<RunStatus>> cancel = executor
				.submit(() -> store.cancel(run.conversationId(), run.runId()));

			assertThat(ChatTestSupport.completeWithin(cancel, 1_000, "Cancel with an in-flight chunk"))
				.contains(RunStatus.CANCELLED);
			assertThat(store.history(run.conversationId()))
				.hasValueSatisfying(history -> assertThat(history).isEmpty());
			assertThat(service.sendChunkIfRunning(run, emitter, 3, "Synthetic late chunk")).isFalse();
			assertThat(chunk.isDone()).isFalse();

			releaseSend.countDown();
			assertThat(chunk.get(2, TimeUnit.SECONDS)).isTrue();
		}
		finally {
			releaseSend.countDown();
			executor.shutdownNow();
		}
	}

	@Test
	void disconnectDoesNotWaitForInFlightChunkAndTerminalRejectsNewOutput() throws Exception {
		ChatProperties properties = properties();
		ChatStore store = store(properties);
		ChatStore.AcceptedRun run = store.accept(UUID.randomUUID(), UUID.randomUUID(), true,
				"Synthetic disconnect during send");
		FakeChatService service = service(properties, store);
		SseEmitter emitter = mock(SseEmitter.class);
		CountDownLatch sendEntered = new CountDownLatch(1);
		CountDownLatch releaseSend = new CountDownLatch(1);
		doAnswer(invocation -> {
			sendEntered.countDown();
			assertThat(releaseSend.await(2, TimeUnit.SECONDS)).isTrue();
			return null;
		}).when(emitter).send(any(SseEmitter.SseEventBuilder.class));
		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			Future<Boolean> chunk = executor.submit(
					() -> service.sendChunkIfRunning(run, emitter, 2, "Synthetic chunk"));
			assertThat(sendEntered.await(2, TimeUnit.SECONDS)).isTrue();

			Future<Boolean> disconnect = executor.submit(() -> store.cancelForDisconnect(run));

			assertThat(ChatTestSupport.completeWithin(disconnect, 1_000, "Disconnect with an in-flight chunk"))
				.isTrue();
			assertThat(store.status(run.conversationId(), run.runId())).contains(RunStatus.CANCELLED);
			assertThat(store.history(run.conversationId()))
				.hasValueSatisfying(history -> assertThat(history).isEmpty());
			assertThat(service.sendChunkIfRunning(run, emitter, 3, "Synthetic late chunk")).isFalse();
			assertThat(chunk.isDone()).isFalse();

			releaseSend.countDown();
			assertThat(chunk.get(2, TimeUnit.SECONDS)).isTrue();
		}
		finally {
			releaseSend.countDown();
			executor.shutdownNow();
		}
	}

	@Test
	void cancelBeforeChunkSuppressesTheBusinessOutput() throws Exception {
		ChatProperties properties = properties();
		ChatStore store = store(properties);
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		ChatStore.AcceptedRun run = store.accept(conversationId, runId, true, "Synthetic canceled chunk");
		FakeChatService service = service(properties, store);
		SseEmitter emitter = mock(SseEmitter.class);

		assertThat(store.cancel(conversationId, runId)).contains(RunStatus.CANCELLED);

		assertThat(service.sendChunkIfRunning(run, emitter, 2, "Late chunk")).isFalse();
		verify(emitter, never()).send(any(SseEmitter.SseEventBuilder.class));
	}

	private ChatStore store(ChatProperties properties) {
		return new ChatStore(properties, Clock.fixed(Instant.parse("2026-12-09T00:00:00Z"),
				ZoneOffset.UTC));
	}

	private FakeChatService service(ChatProperties properties, ChatStore store) {
		return new FakeChatService(properties, new DeterministicFakeResponder(properties),
				mock(AsyncTaskExecutor.class), new ChatCapacityLimiter(), store,
				Clock.fixed(Instant.parse("2026-12-09T00:00:00Z"), ZoneOffset.UTC));
	}

	private ChatProperties properties() {
		return new ChatProperties(500, 2000, 32, 2, 32, 20, 40, 640, 1280, 50000,
				Duration.ZERO, Duration.ofSeconds(10), Duration.ofSeconds(15),
				Duration.ofMinutes(30), Duration.ofSeconds(60));
	}

}
