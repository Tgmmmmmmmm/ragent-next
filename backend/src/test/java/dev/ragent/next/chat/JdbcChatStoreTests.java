package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.PlatformTransactionManager;

@SpringBootTest
@DisplayName("REL-03 PostgreSQL conversation, Run and Turn persistence")
class JdbcChatStoreTests extends PostgresIntegrationTest {

	@Autowired
	private ChatStore store;

	@Autowired
	private ConversationService conversations;

	@Autowired
	private Flyway flyway;

	@Autowired
	private PlatformTransactionManager transactionManager;

	@Autowired
	private ChatProperties chatProperties;

	@Autowired
	private Clock clock;

	@Test
	void succeedsExactlyOnceAndPersistsTheTurn() {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		ChatStore.AcceptedRun run = store.accept(TEST_ACCOUNT_ID, conversationId, runId, true,
				"Synthetic first");

		assertThat(store.succeed(run, "Synthetic answer")).isTrue();
		assertThat(store.succeed(run, "Second answer")).isFalse();
		assertThat(store.fail(run, "late_failure")).isFalse();
		assertThat(store.status(TEST_ACCOUNT_ID, conversationId, runId)).contains(RunStatus.SUCCEEDED);
		assertThat(store.history(TEST_ACCOUNT_ID, conversationId)).hasValueSatisfying(history ->
				assertThat(history).containsExactly(new ChatStore.TurnRecord("Synthetic first", "Synthetic answer")));
		assertThat(conversations.list(TEST_ACCOUNT_ID, 0, 50).items())
			.anySatisfy(conversation -> assertThat(conversation.title()).isEqualTo("Synthetic first"));
	}

	@Test
	void failedRunCommitsNoTurnAndNextRunUsesOnlyPriorSuccesses() {
		UUID conversationId = UUID.randomUUID();
		ChatStore.AcceptedRun first = store.accept(TEST_ACCOUNT_ID, conversationId, UUID.randomUUID(), true,
				"Synthetic first");
		assertThat(store.succeed(first, "First answer")).isTrue();
		store.workerExited(first);

		ChatStore.AcceptedRun failed = store.accept(TEST_ACCOUNT_ID, conversationId, UUID.randomUUID(), false,
				"Synthetic failure");
		assertThat(failed.history()).containsExactly(new ChatStore.TurnRecord("Synthetic first", "First answer"));
		assertThat(store.fail(failed, "internal_error")).isTrue();
		store.workerExited(failed);

		ChatStore.AcceptedRun finalRun = store.accept(TEST_ACCOUNT_ID, conversationId, UUID.randomUUID(), false,
				"Synthetic final");
		assertThat(finalRun.history()).containsExactly(new ChatStore.TurnRecord("Synthetic first", "First answer"));
		assertThat(store.history(TEST_ACCOUNT_ID, conversationId)).hasValueSatisfying(history ->
				assertThat(history).hasSize(1));
		store.fail(finalRun, "cleanup");
		store.workerExited(finalRun);
	}

	@Test
	void idempotencyDistinguishesDuplicateRunFromBindingConflict() {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		ChatStore.AcceptedRun run = store.accept(TEST_ACCOUNT_ID, conversationId, runId, true,
				"Synthetic original");
		assertThatThrownBy(() -> store.accept(TEST_ACCOUNT_ID, conversationId, runId, true, "Synthetic original"))
			.isInstanceOfSatisfying(ChatApiException.class, exception -> {
				assertThat(exception.code()).isEqualTo("duplicate_run");
				assertThat(exception.runStatus()).isEqualTo("RUNNING");
			});
		assertThat(store.succeed(run, "Synthetic answer")).isTrue();
		assertThatThrownBy(() -> store.accept(TEST_ACCOUNT_ID, conversationId, runId, true, "Synthetic original"))
			.isInstanceOfSatisfying(ChatApiException.class, exception -> {
				assertThat(exception.code()).isEqualTo("duplicate_run");
				assertThat(exception.runStatus()).isEqualTo("SUCCEEDED");
			});
		assertThatThrownBy(() -> store.accept(TEST_ACCOUNT_ID, conversationId, runId, true, "Synthetic changed"))
			.isInstanceOfSatisfying(ChatApiException.class, exception ->
					assertThat(exception.code()).isEqualTo("idempotency_conflict"));
		store.workerExited(run);
	}

	@Test
	void keepsTheConversationWorkerSlotUntilPhysicalExit() {
		UUID conversationId = UUID.randomUUID();
		ChatStore.AcceptedRun first = store.accept(TEST_ACCOUNT_ID, conversationId, UUID.randomUUID(), true,
				"Synthetic active");
		assertThatThrownBy(() -> store.accept(TEST_ACCOUNT_ID, conversationId, UUID.randomUUID(), false,
				"Synthetic concurrent"))
			.isInstanceOfSatisfying(ChatApiException.class, exception ->
					assertThat(exception.code()).isEqualTo("conversation_busy"));

		assertThat(store.succeed(first, "Synthetic answer")).isTrue();
		assertThat(store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId)).isTrue();
		assertThatThrownBy(() -> store.accept(TEST_ACCOUNT_ID, conversationId, UUID.randomUUID(), false,
				"Synthetic before exit"))
			.isInstanceOfSatisfying(ChatApiException.class, exception ->
					assertThat(exception.code()).isEqualTo("conversation_busy"));

		store.workerExited(first);
		ChatStore.AcceptedRun next = store.accept(TEST_ACCOUNT_ID, conversationId, UUID.randomUUID(), false,
				"Synthetic after exit");
		assertThat(next.history()).hasSize(1);
		store.fail(next, "cleanup");
		store.workerExited(next);
	}

	@Test
	void cancellationAndCompletionCompeteForOneTerminalState() {
		UUID canceledConversation = UUID.randomUUID();
		UUID canceledRun = UUID.randomUUID();
		ChatStore.AcceptedRun canceled = store.accept(TEST_ACCOUNT_ID, canceledConversation, canceledRun, true,
				"Synthetic canceled");
		assertThat(store.cancel(TEST_ACCOUNT_ID, canceledConversation, canceledRun)).contains(RunStatus.CANCELLED);
		assertThat(store.succeed(canceled, "Late success")).isFalse();
		assertThat(store.history(TEST_ACCOUNT_ID, canceledConversation))
			.hasValueSatisfying(history -> assertThat(history).isEmpty());
		store.workerExited(canceled);

		UUID succeededConversation = UUID.randomUUID();
		UUID succeededRun = UUID.randomUUID();
		ChatStore.AcceptedRun succeeded = store.accept(TEST_ACCOUNT_ID, succeededConversation, succeededRun, true,
				"Synthetic success");
		assertThat(store.succeed(succeeded, "Committed success")).isTrue();
		assertThat(store.cancel(TEST_ACCOUNT_ID, succeededConversation, succeededRun)).contains(RunStatus.SUCCEEDED);
		store.workerExited(succeeded);
	}

	@Test
	void scopesConversationsAndRunsToTheirOwner() {
		UUID otherAccount = UUID.randomUUID();
		jdbc.sql("""
				insert into account (id, username, password_hash, enabled, created_at, updated_at)
				values (:id, :username, :hash, true, :now, :now)
				""")
			.param("id", otherAccount)
			.param("username", "other-" + otherAccount)
			.param("hash", TEST_PASSWORD_HASH)
			.param("now", Timestamp.from(Instant.now()))
			.update();
		UUID conversationId = UUID.randomUUID();
		ChatStore.AcceptedRun run = store.accept(TEST_ACCOUNT_ID, conversationId, UUID.randomUUID(), true,
				"Synthetic owned");

		assertThat(store.history(otherAccount, conversationId)).isEmpty();
		assertThat(store.cancel(otherAccount, conversationId, run.runId())).isEmpty();
		assertThatThrownBy(() -> store.accept(otherAccount, conversationId, UUID.randomUUID(), false,
				"Synthetic cross-account"))
			.isInstanceOfSatisfying(ChatApiException.class, exception -> {
				assertThat(exception.code()).isEqualTo("conversation_not_found");
				assertThat(exception.status().value()).isEqualTo(404);
			});
		assertThat(conversations.list(otherAccount, 0, 50).items()).isEmpty();
		store.fail(run, "cleanup");
		store.workerExited(run);
	}

	@Test
	void deletingAConversationClearsTextButKeepsRunMetadata() {
		UUID conversationId = UUID.randomUUID();
		ChatStore.AcceptedRun run = store.accept(TEST_ACCOUNT_ID, conversationId, UUID.randomUUID(), true,
				"Synthetic deletable");
		assertThat(store.succeed(run, "Synthetic answer")).isTrue();
		store.workerExited(run);

		conversations.delete(TEST_ACCOUNT_ID, conversationId);

		assertThatThrownBy(() -> conversations.turns(TEST_ACCOUNT_ID, conversationId, 0, 20))
			.isInstanceOfSatisfying(ChatApiException.class, exception ->
					assertThat(exception.status().value()).isEqualTo(404));
		assertThat(count("chat_turn", conversationId)).isZero();
		assertThat(count("chat_run", conversationId)).isEqualTo(1);
	}

	@Test
	void marksRunningRunsFailedOnRestartRecovery() {
		UUID conversationId = UUID.randomUUID();
		ChatStore.AcceptedRun run = store.accept(TEST_ACCOUNT_ID, conversationId, UUID.randomUUID(), true,
				"Synthetic interrupted");

		new RunRecovery(jdbc, Clock.systemUTC(), flyway).recoverInterruptedRuns();

		assertThat(store.status(TEST_ACCOUNT_ID, conversationId, run.runId())).contains(RunStatus.FAILED);
		assertThat(store.terminal(TEST_ACCOUNT_ID, conversationId, run.runId()))
			.contains(new ChatStore.RunTerminal(RunStatus.FAILED, "restart_interrupted"));
		assertThat(store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId)).isFalse();
	}

	@Test
	void historySurvivesANewStoreInstance() {
		UUID conversationId = UUID.randomUUID();
		ChatStore.AcceptedRun run = store.accept(TEST_ACCOUNT_ID, conversationId, UUID.randomUUID(), true,
				"Synthetic durable");
		assertThat(store.succeed(run, "Durable answer")).isTrue();
		store.workerExited(run);

		ChatStore restarted = new JdbcChatStore(jdbc, transactionManager, chatProperties, clock);

		assertThat(restarted.history(TEST_ACCOUNT_ID, conversationId)).hasValueSatisfying(history ->
				assertThat(history).containsExactly(new ChatStore.TurnRecord("Synthetic durable", "Durable answer")));
	}

	@Test
	void concurrentAdmissionsAllowOnlyOneWorkerPerConversation() throws Exception {
		UUID conversationId = conversations.create(TEST_ACCOUNT_ID).id();
		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			List<Callable<Object>> tasks = new ArrayList<>();
			for (int index = 0; index < 2; index++) {
				tasks.add(() -> {
					try {
						return store.accept(TEST_ACCOUNT_ID, conversationId, UUID.randomUUID(), false,
								"Synthetic concurrent " + UUID.randomUUID());
					}
					catch (ChatApiException exception) {
						return exception;
					}
				});
			}
			List<Future<Object>> results = executor.invokeAll(tasks);
			long accepted = 0;
			long busy = 0;
			for (Future<Object> result : results) {
				Object value = result.get();
				if (value instanceof ChatStore.AcceptedRun run) {
					accepted++;
					store.fail(run, "cleanup");
					store.workerExited(run);
				}
				else if (value instanceof ChatApiException exception
						&& "conversation_busy".equals(exception.code())) {
					busy++;
				}
			}
			assertThat(accepted).isEqualTo(1);
			assertThat(busy).isEqualTo(1);
		}
		finally {
			executor.shutdownNow();
		}
	}

	private int count(String table, UUID conversationId) {
		return jdbc.sql("select count(*) from " + table + " where conversation_id = :conversationId")
			.param("conversationId", conversationId)
			.query(Integer.class)
			.single();
	}

}
