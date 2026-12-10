package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import dev.ragent.next.identity.AccountPrincipal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Timeout(15)
class ChatServiceTests {

	private static final AccountPrincipal ACCOUNT = new AccountPrincipal(
			PostgresIntegrationTest.TEST_ACCOUNT_ID, PostgresIntegrationTest.TEST_USERNAME,
			PostgresIntegrationTest.TEST_PASSWORD_HASH, true, 0);

	@Test
	void executorRejectionReturns503AndRollsBackTheAcceptedRun() {
		ChatProperties properties = properties();
		InMemoryChatStore store = new InMemoryChatStore(properties);
		ChatCapacityLimiter capacity = new ChatCapacityLimiter();
		AsyncTaskExecutor executor = mock(AsyncTaskExecutor.class);
		doThrow(new RejectedExecutionException("synthetic rejection")).when(executor).execute(any(Runnable.class));
		ChatService service = new ChatService(properties,
				new FakeChatModelClient(new DeterministicFakeResponder(properties)), executor, capacity, store);
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();

		assertThatThrownBy(() -> service.start(ACCOUNT,
				new ChatRequest(conversationId, runId, true, "Synthetic rejected executor")))
			.isInstanceOfSatisfying(ChatApiException.class, exception -> {
				assertThat(exception.status().value()).isEqualTo(503);
				assertThat(exception.code()).isEqualTo("executor_unavailable");
			});
		assertThat(store.conversationCount()).isZero();
		assertThat(store.status(ACCOUNT.id(), conversationId, runId)).isEmpty();
		assertThat(capacity.tryAcquire(properties.maxConcurrent())).isTrue();
		capacity.release();
	}

	@Test
	void cancelDoesNotWaitForInFlightChunkAndTerminalRejectsNewOutput() throws Exception {
		ChatProperties properties = properties();
		InMemoryChatStore store = store(properties);
		ChatStore.AcceptedRun run = store.accept(ACCOUNT.id(), ACCOUNT.sessionVersion(), UUID.randomUUID(), UUID.randomUUID(), true,
				"Synthetic in-flight chunk");
		ChatService service = service(properties, store);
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
				.submit(() -> store.cancel(ACCOUNT.id(), run.conversationId(), run.runId()));

			assertThat(ChatTestSupport.completeWithin(cancel, 1_000, "Cancel with an in-flight chunk"))
				.contains(RunStatus.CANCELLED);
			assertThat(store.history(ACCOUNT.id(), run.conversationId()))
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
		InMemoryChatStore store = store(properties);
		ChatStore.AcceptedRun run = store.accept(ACCOUNT.id(), ACCOUNT.sessionVersion(), UUID.randomUUID(), UUID.randomUUID(), true,
				"Synthetic disconnect during send");
		ChatService service = service(properties, store);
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
			assertThat(store.status(ACCOUNT.id(), run.conversationId(), run.runId()))
				.contains(RunStatus.CANCELLED);
			assertThat(store.history(ACCOUNT.id(), run.conversationId()))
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
		InMemoryChatStore store = store(properties);
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		ChatStore.AcceptedRun run = store.accept(ACCOUNT.id(), ACCOUNT.sessionVersion(), conversationId, runId, true,
				"Synthetic canceled chunk");
		ChatService service = service(properties, store);
		SseEmitter emitter = mock(SseEmitter.class);

		assertThat(store.cancel(ACCOUNT.id(), conversationId, runId)).contains(RunStatus.CANCELLED);

		assertThat(service.sendChunkIfRunning(run, emitter, 2, "Late chunk")).isFalse();
		verify(emitter, never()).send(any(SseEmitter.SseEventBuilder.class));
	}

	private InMemoryChatStore store(ChatProperties properties) {
		return new InMemoryChatStore(properties);
	}

	private ChatService service(ChatProperties properties, InMemoryChatStore store) {
		return new ChatService(properties, new FakeChatModelClient(new DeterministicFakeResponder(properties)),
				mock(AsyncTaskExecutor.class), new ChatCapacityLimiter(), store);
	}

	private ChatProperties properties() {
		return new ChatProperties(8000, 16000, 32768, 4096, 32, 2, 32, 20, 40, 640,
				1280, 480000, Duration.ZERO, Duration.ofSeconds(10),
				Duration.ofSeconds(15));
	}

}
