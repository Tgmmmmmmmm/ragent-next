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
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.Test;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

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
	void inFlightChunkFinishesBeforeCancelAndAnotherRunIsNotBlocked() throws Exception {
		ChatProperties properties = properties();
		ChatStore store = store(properties);
		ChatStore.AcceptedRun run = store.accept(UUID.randomUUID(), UUID.randomUUID(), true,
				"Synthetic in-flight chunk");
		UUID otherConversation = UUID.randomUUID();
		UUID otherRun = UUID.randomUUID();
		store.accept(otherConversation, otherRun, true, "Synthetic other run");
		FakeChatService service = service(properties, store);
		SseEmitter emitter = mock(SseEmitter.class);
		CountDownLatch sendEntered = new CountDownLatch(1);
		CountDownLatch releaseSend = new CountDownLatch(1);
		doAnswer(invocation -> {
			sendEntered.countDown();
			assertThat(releaseSend.await(2, TimeUnit.SECONDS)).isTrue();
			return null;
		}).when(emitter).send(any(SseEmitter.SseEventBuilder.class));
		ExecutorService executor = Executors.newFixedThreadPool(3);
		try {
			Future<Boolean> chunk = executor.submit(
					() -> service.sendChunkIfRunning(run, emitter, 2, "Synthetic chunk"));
			assertThat(sendEntered.await(2, TimeUnit.SECONDS)).isTrue();

			CountDownLatch cancelStarted = new CountDownLatch(1);
			Future<Optional<RunStatus>> cancel = executor.submit(() -> {
				cancelStarted.countDown();
				return store.cancel(run.conversationId(), run.runId());
			});
			assertThat(cancelStarted.await(2, TimeUnit.SECONDS)).isTrue();
			assertThatThrownBy(() -> cancel.get(100, TimeUnit.MILLISECONDS))
				.isInstanceOf(TimeoutException.class);
			assertThat(store.status(run.conversationId(), run.runId())).contains(RunStatus.RUNNING);

			assertThat(executor.submit(() -> store.cancel(otherConversation, otherRun))
				.get(1, TimeUnit.SECONDS)).contains(RunStatus.CANCELLED);

			releaseSend.countDown();
			assertThat(chunk.get(2, TimeUnit.SECONDS)).isTrue();
			assertThat(cancel.get(2, TimeUnit.SECONDS)).contains(RunStatus.CANCELLED);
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
