package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;

import org.junit.jupiter.api.Test;
import org.springframework.core.task.AsyncTaskExecutor;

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

	private ChatProperties properties() {
		return new ChatProperties(500, 2000, 32, 2, 32, 20, 40, 640, 1280, 50000,
				Duration.ZERO, Duration.ofSeconds(10), Duration.ofSeconds(15),
				Duration.ofMinutes(30), Duration.ofSeconds(60));
	}

}
