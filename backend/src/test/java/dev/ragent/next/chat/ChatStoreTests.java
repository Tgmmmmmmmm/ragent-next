package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

class ChatStoreTests {

	@Test
	void commitsExactlyOneSuccessAndDoesNotChangeTerminalState() {
		ChatStore store = new ChatStore(properties(32, 20, 40, 640, 1280), new MutableClock());
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();

		ChatStore.AcceptedRun run = store.accept(conversationId, runId, true, "Synthetic first");
		assertThat(store.succeed(run, "Synthetic answer")).isTrue();
		assertThat(store.succeed(run, "Second answer")).isFalse();
		assertThat(store.fail(run, "late_failure")).isFalse();
		assertThat(store.status(conversationId, runId)).contains(RunStatus.SUCCEEDED);
		assertThat(store.history(conversationId)).hasValueSatisfying(history -> {
			assertThat(history).containsExactly(
					new ChatStore.TurnRecord("Synthetic first", "Synthetic answer"));
		});
	}

	@Test
	void failedRunCommitsNoTurnAndNextRunUsesOnlyPriorSuccesses() {
		ChatStore store = new ChatStore(properties(32, 20, 40, 640, 1280), new MutableClock());
		UUID conversationId = UUID.randomUUID();
		UUID firstRunId = UUID.randomUUID();
		UUID failedRunId = UUID.randomUUID();
		UUID finalRunId = UUID.randomUUID();

		ChatStore.AcceptedRun first = store.accept(conversationId, firstRunId, true, "Synthetic first");
		store.succeed(first, "First answer");
		store.workerExited(conversationId, firstRunId);

		ChatStore.AcceptedRun failed = store.accept(conversationId, failedRunId, false, "Synthetic failure");
		assertThat(failed.history()).containsExactly(new ChatStore.TurnRecord("Synthetic first", "First answer"));
		store.fail(failed, "internal_error");
		store.workerExited(conversationId, failedRunId);

		ChatStore.AcceptedRun finalRun = store.accept(conversationId, finalRunId, false, "Synthetic final");
		assertThat(finalRun.history()).containsExactly(new ChatStore.TurnRecord("Synthetic first", "First answer"));
		assertThat(store.history(conversationId)).hasValueSatisfying(history -> assertThat(history).hasSize(1));
	}

	@Test
	void idempotencyDistinguishesDuplicateRunFromBindingConflict() {
		ChatStore store = new ChatStore(properties(32, 20, 40, 640, 1280), new MutableClock());
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		ChatStore.AcceptedRun run = store.accept(conversationId, runId, true, "Synthetic original");
		assertThatThrownBy(() -> store.accept(conversationId, runId, true, "Synthetic original"))
			.isInstanceOfSatisfying(ChatApiException.class, exception -> {
				assertThat(exception.code()).isEqualTo("duplicate_run");
				assertThat(exception.runStatus()).isEqualTo("RUNNING");
			});
		store.succeed(run, "Synthetic answer");

		assertThatThrownBy(() -> store.accept(conversationId, runId, true, "Synthetic original"))
			.isInstanceOfSatisfying(ChatApiException.class, exception -> {
				assertThat(exception.code()).isEqualTo("duplicate_run");
				assertThat(exception.runStatus()).isEqualTo("SUCCEEDED");
			});
		assertThatThrownBy(() -> store.accept(conversationId, runId, true, "Synthetic changed"))
			.isInstanceOfSatisfying(ChatApiException.class, exception -> {
				assertThat(exception.code()).isEqualTo("idempotency_conflict");
				assertThat(exception.runStatus()).isEqualTo("SUCCEEDED");
			});
	}

	@Test
	void rejectsADifferentRunWhileTheConversationWorkerIsActive() {
		ChatStore store = new ChatStore(properties(32, 20, 40, 640, 1280), new MutableClock());
		UUID conversationId = UUID.randomUUID();
		UUID activeRunId = UUID.randomUUID();
		store.accept(conversationId, activeRunId, true, "Synthetic active");

		assertThatThrownBy(() -> store.accept(conversationId, UUID.randomUUID(), false, "Synthetic concurrent"))
			.isInstanceOfSatisfying(ChatApiException.class, exception -> {
				assertThat(exception.code()).isEqualTo("conversation_busy");
				assertThat(exception.runStatus()).isEqualTo("RUNNING");
			});
	}

	@Test
	void disconnectCancellationIsOneTerminalTransitionAndCommitsNoTurn() {
		ChatStore store = new ChatStore(properties(32, 20, 40, 640, 1280), new MutableClock());
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		ChatStore.AcceptedRun run = store.accept(conversationId, runId, true, "Synthetic disconnect");

		assertThat(store.cancelForDisconnect(run)).isTrue();
		assertThat(store.cancelForDisconnect(run)).isFalse();
		assertThat(store.succeed(run, "Late answer")).isFalse();
		assertThat(store.status(conversationId, runId)).contains(RunStatus.CANCELLED);
		assertThat(store.history(conversationId)).hasValueSatisfying(history -> assertThat(history).isEmpty());
	}

	@Test
	void cancellationAndCompletionCompeteForOneTerminalStateInBothOrders() {
		ChatStore canceledFirst = new ChatStore(properties(32, 20, 40, 640, 1280), new MutableClock());
		UUID canceledConversation = UUID.randomUUID();
		UUID canceledRun = UUID.randomUUID();
		ChatStore.AcceptedRun canceled = canceledFirst.accept(canceledConversation, canceledRun, true,
				"Synthetic canceled first");

		assertThat(canceledFirst.cancel(canceledConversation, canceledRun)).contains(RunStatus.CANCELLED);
		assertThat(canceledFirst.succeed(canceled, "Late success")).isFalse();
		assertThat(canceledFirst.fail(canceled, "late_failure")).isFalse();
		assertThat(canceledFirst.cancel(canceledConversation, canceledRun)).contains(RunStatus.CANCELLED);
		assertThat(canceledFirst.history(canceledConversation))
			.hasValueSatisfying(history -> assertThat(history).isEmpty());

		ChatStore succeededFirst = new ChatStore(properties(32, 20, 40, 640, 1280), new MutableClock());
		UUID succeededConversation = UUID.randomUUID();
		UUID succeededRun = UUID.randomUUID();
		ChatStore.AcceptedRun succeeded = succeededFirst.accept(succeededConversation, succeededRun, true,
				"Synthetic success first");

		assertThat(succeededFirst.succeed(succeeded, "Committed success")).isTrue();
		assertThat(succeededFirst.cancel(succeededConversation, succeededRun)).contains(RunStatus.SUCCEEDED);
		assertThat(succeededFirst.status(succeededConversation, succeededRun)).contains(RunStatus.SUCCEEDED);
		assertThat(succeededFirst.history(succeededConversation)).hasValueSatisfying(history -> {
			assertThat(history).containsExactly(
					new ChatStore.TurnRecord("Synthetic success first", "Committed success"));
		});
	}

	@Test
	void cancellationOfAFinishedFailureReturnsTheActualTerminalState() {
		ChatStore store = new ChatStore(properties(32, 20, 40, 640, 1280), new MutableClock());
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		ChatStore.AcceptedRun run = store.accept(conversationId, runId, true, "Synthetic failure first");

		assertThat(store.fail(run, "internal_error")).isTrue();
		assertThat(store.cancel(conversationId, runId)).contains(RunStatus.FAILED);
		assertThat(store.terminal(conversationId, runId))
			.contains(new ChatStore.RunTerminal(RunStatus.FAILED, "internal_error"));
	}

	@Test
	void expiresIdleConversationsImmediatelyAndProtectsActiveWorkers() {
		MutableClock clock = new MutableClock();
		ChatStore store = new ChatStore(properties(32, 20, 40, 640, 1280), clock);
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		ChatStore.AcceptedRun run = store.accept(conversationId, runId, true, "Synthetic active");
		store.succeed(run, "Synthetic answer");

		clock.advance(Duration.ofMinutes(30));
		store.cleanupExpired();
		assertThat(store.conversationCount()).isEqualTo(1);

		store.workerExited(conversationId, runId);
		store.cleanupExpired();
		assertThat(store.conversationCount()).isZero();
		assertThatThrownBy(() -> store.accept(conversationId, UUID.randomUUID(), false, "Synthetic expired"))
			.isInstanceOfSatisfying(ChatApiException.class,
					exception -> assertThat(exception.code()).isEqualTo("conversation_not_found"));
	}

	@Test
	void canceledRunsStillProtectTheirConversationUntilTheWorkerExits() {
		MutableClock clock = new MutableClock();
		ChatStore store = new ChatStore(properties(32, 20, 40, 640, 1280), clock);
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		store.accept(conversationId, runId, true, "Synthetic canceled worker");
		assertThat(store.cancel(conversationId, runId)).contains(RunStatus.CANCELLED);

		clock.advance(Duration.ofMinutes(30));
		store.cleanupExpired();
		assertThat(store.conversationCount()).isEqualTo(1);

		store.workerExited(conversationId, runId);
		store.cleanupExpired();
		assertThat(store.conversationCount()).isZero();
	}

	@Test
	void cancelAccessImmediatelyExpiresAnIdleConversation() {
		MutableClock clock = new MutableClock();
		ChatStore store = new ChatStore(properties(32, 20, 40, 640, 1280), clock);
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		ChatStore.AcceptedRun run = store.accept(conversationId, runId, true, "Synthetic expired cancel");
		store.succeed(run, "Synthetic answer");
		store.workerExited(conversationId, runId);

		clock.advance(Duration.ofMinutes(30));

		assertThat(store.cancel(conversationId, runId)).isEmpty();
		assertThat(store.conversationCount()).isZero();
		assertThat(store.status(conversationId, runId)).isEmpty();
	}

	@Test
	void reservesSuccessfulTurnSlotsForConcurrentAdmissions() {
		ChatStore store = new ChatStore(properties(2, 1, 40, 1, 40), new MutableClock());
		UUID firstConversation = UUID.randomUUID();
		UUID firstRun = UUID.randomUUID();
		ChatStore.AcceptedRun accepted = store.accept(firstConversation, firstRun, true, "Synthetic first slot");

		assertThatThrownBy(() -> store.accept(UUID.randomUUID(), UUID.randomUUID(), true,
				"Synthetic second slot"))
			.isInstanceOfSatisfying(ChatApiException.class, exception -> {
				assertThat(exception.code()).isEqualTo("capacity_exhausted");
				assertThat(exception.status().value()).isEqualTo(429);
			});

		store.fail(accepted, "synthetic_failure");
		ChatStore.AcceptedRun replacement = store.accept(UUID.randomUUID(), UUID.randomUUID(), true,
				"Synthetic replacement slot");
		assertThat(store.succeed(replacement, "Synthetic replacement answer")).isTrue();
	}

	@Test
	void enforcesConversationTurnAndRunLimitsWithoutEvictingActiveState() {
		ChatStore conversationLimited = new ChatStore(properties(1, 20, 40, 640, 1280), new MutableClock());
		conversationLimited.accept(UUID.randomUUID(), UUID.randomUUID(), true, "Synthetic first");
		assertThatThrownBy(() -> conversationLimited.accept(UUID.randomUUID(), UUID.randomUUID(), true,
				"Synthetic second"))
			.isInstanceOfSatisfying(ChatApiException.class, exception -> {
				assertThat(exception.code()).isEqualTo("capacity_exhausted");
				assertThat(exception.status().value()).isEqualTo(429);
			});

		ChatStore turnLimited = new ChatStore(properties(32, 1, 40, 640, 1280), new MutableClock());
		UUID turnConversation = UUID.randomUUID();
		UUID turnRun = UUID.randomUUID();
		ChatStore.AcceptedRun turn = turnLimited.accept(turnConversation, turnRun, true, "Synthetic turn");
		turnLimited.succeed(turn, "Synthetic answer");
		turnLimited.workerExited(turnConversation, turnRun);
		assertThatThrownBy(() -> turnLimited.accept(turnConversation, UUID.randomUUID(), false, "Synthetic more"))
			.isInstanceOfSatisfying(ChatApiException.class,
					exception -> assertThat(exception.code()).isEqualTo("turn_limit"));

		ChatStore runLimited = new ChatStore(properties(32, 20, 1, 640, 1280), new MutableClock());
		UUID runConversation = UUID.randomUUID();
		UUID firstRun = UUID.randomUUID();
		ChatStore.AcceptedRun run = runLimited.accept(runConversation, firstRun, true, "Synthetic run");
		runLimited.fail(run, "internal_error");
		runLimited.workerExited(runConversation, firstRun);
		assertThatThrownBy(() -> runLimited.accept(runConversation, UUID.randomUUID(), false, "Synthetic more"))
			.isInstanceOfSatisfying(ChatApiException.class,
					exception -> assertThat(exception.code()).isEqualTo("run_limit"));
	}

	private ChatProperties properties(int maxConversations, int maxTurns, int maxRuns,
			int maxGlobalTurns, int maxGlobalRuns) {
		return new ChatProperties(500, 2000, 32, 2, maxConversations, maxTurns, maxRuns,
				maxGlobalTurns, maxGlobalRuns, 50000, Duration.ZERO, Duration.ofSeconds(10),
				Duration.ofSeconds(15), Duration.ofMinutes(30), Duration.ofSeconds(60));
	}

	private static final class MutableClock extends Clock {

		private final AtomicReference<Instant> current = new AtomicReference<>(
				Instant.parse("2026-12-08T00:00:00Z"));

		private void advance(Duration duration) {
			current.updateAndGet(instant -> instant.plus(duration));
		}

		@Override
		public ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}

		@Override
		public Instant instant() {
			return current.get();
		}

	}

}
