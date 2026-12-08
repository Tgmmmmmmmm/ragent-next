package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

class ChatStoreConcurrencyTests {

	@Test
	void onlyOneConcurrentSameRunAdmissionWins() throws Exception {
		ChatStore store = store();
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();

		List<AdmissionOutcome> outcomes = runTogether(
				() -> accept(store, conversationId, runId, true, "Synthetic same"),
				() -> accept(store, conversationId, runId, true, "Synthetic same"));

		assertThat(outcomes).filteredOn(AdmissionOutcome::accepted).hasSize(1);
		assertThat(outcomes).filteredOn(outcome -> outcome.errorCode() != null)
			.singleElement()
			.satisfies(outcome -> {
				assertThat(outcome.errorCode()).isEqualTo("duplicate_run");
				assertThat(outcome.runStatus()).isEqualTo("RUNNING");
			});
	}

	@Test
	void onlyOneConcurrentDifferentRunInTheSameConversationWins() throws Exception {
		ChatStore store = store();
		UUID conversationId = UUID.randomUUID();
		UUID seedRunId = UUID.randomUUID();
		ChatStore.AcceptedRun seed = store.accept(conversationId, seedRunId, true, "Synthetic seed");
		store.succeed(seed, "Synthetic seed answer");
		store.workerExited(conversationId, seedRunId);

		List<AdmissionOutcome> outcomes = runTogether(
				() -> accept(store, conversationId, UUID.randomUUID(), false, "Synthetic left"),
				() -> accept(store, conversationId, UUID.randomUUID(), false, "Synthetic right"));

		assertThat(outcomes).filteredOn(AdmissionOutcome::accepted).hasSize(1);
		assertThat(outcomes).filteredOn(outcome -> outcome.errorCode() != null)
			.singleElement()
			.satisfies(outcome -> {
				assertThat(outcome.errorCode()).isEqualTo("conversation_busy");
				assertThat(outcome.runStatus()).isEqualTo("RUNNING");
			});
	}

	private List<AdmissionOutcome> runTogether(ThrowingSupplier first, ThrowingSupplier second)
			throws Exception {
		CountDownLatch ready = new CountDownLatch(2);
		CountDownLatch start = new CountDownLatch(1);
		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			Future<AdmissionOutcome> left = executor.submit(() -> race(ready, start, first));
			Future<AdmissionOutcome> right = executor.submit(() -> race(ready, start, second));
			assertThat(ready.await(2, TimeUnit.SECONDS)).isTrue();
			start.countDown();
			return List.of(left.get(2, TimeUnit.SECONDS), right.get(2, TimeUnit.SECONDS));
		}
		finally {
			start.countDown();
			executor.shutdownNow();
		}
	}

	private AdmissionOutcome race(CountDownLatch ready, CountDownLatch start, ThrowingSupplier supplier) {
		ready.countDown();
		try {
			if (!start.await(2, TimeUnit.SECONDS)) {
				throw new IllegalStateException("Concurrent admission did not start");
			}
			return supplier.get();
		}
		catch (Exception exception) {
			throw new IllegalStateException(exception);
		}
	}

	private AdmissionOutcome accept(ChatStore store, UUID conversationId, UUID runId,
			boolean newConversation, String message) {
		try {
			store.accept(conversationId, runId, newConversation, message);
			return new AdmissionOutcome(true, null, null);
		}
		catch (ChatApiException exception) {
			return new AdmissionOutcome(false, exception.code(), exception.runStatus());
		}
	}

	private ChatStore store() {
		ChatProperties properties = new ChatProperties(500, 2000, 32, 2, 32, 20, 40, 640, 1280,
				50000, Duration.ZERO, Duration.ofSeconds(10), Duration.ofSeconds(15),
				Duration.ofMinutes(30), Duration.ofSeconds(60));
		return new ChatStore(properties, Clock.fixed(Instant.parse("2026-12-08T00:00:00Z"), ZoneOffset.UTC));
	}

	@FunctionalInterface
	private interface ThrowingSupplier {

		AdmissionOutcome get() throws Exception;

	}

	private record AdmissionOutcome(boolean accepted, String errorCode, String runStatus) {
	}

}
