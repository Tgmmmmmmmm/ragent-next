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

import javax.sql.DataSource;

import dev.ragent.next.application.AccountChatCoordinator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;

@SpringBootTest
@DisplayName("REL-03 PostgreSQL conversation, Run and Turn persistence")
class JdbcChatStoreTests extends PostgresIntegrationTest {

	@Autowired
	private ChatStore store;

	@Autowired
	private ConversationService conversations;

	@Autowired
	private AccountChatCoordinator accountChatCoordinator;

	@Autowired
	private PlatformTransactionManager transactionManager;

	@Autowired
	private DataSource dataSource;

	@Autowired
	private ChatProperties chatProperties;

	@Autowired
	private Clock clock;

	@Test
	void succeedsExactlyOnceAndPersistsTheTurn() {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		ChatStore.AcceptedRun run = store.accept(TEST_ACCOUNT_ID, 0, conversationId, runId, true,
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
		ChatStore.AcceptedRun first = store.accept(TEST_ACCOUNT_ID, 0, conversationId, UUID.randomUUID(), true,
				"Synthetic first");
		assertThat(store.succeed(first, "First answer")).isTrue();
		store.workerExited(first);

		ChatStore.AcceptedRun failed = store.accept(TEST_ACCOUNT_ID, 0, conversationId, UUID.randomUUID(), false,
				"Synthetic failure");
		assertThat(failed.history()).containsExactly(new ChatStore.TurnRecord("Synthetic first", "First answer"));
		assertThat(store.fail(failed, "internal_error")).isTrue();
		store.workerExited(failed);

		ChatStore.AcceptedRun finalRun = store.accept(TEST_ACCOUNT_ID, 0, conversationId, UUID.randomUUID(), false,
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
		ChatStore.AcceptedRun run = store.accept(TEST_ACCOUNT_ID, 0, conversationId, runId, true,
				"Synthetic original");
		assertThatThrownBy(() -> store.accept(TEST_ACCOUNT_ID, 0, conversationId, runId, true, "Synthetic original"))
			.isInstanceOfSatisfying(ChatApiException.class, exception -> {
				assertThat(exception.code()).isEqualTo("duplicate_run");
				assertThat(exception.runStatus()).isEqualTo("RUNNING");
			});
		assertThat(store.succeed(run, "Synthetic answer")).isTrue();
		assertThatThrownBy(() -> store.accept(TEST_ACCOUNT_ID, 0, conversationId, runId, true, "Synthetic original"))
			.isInstanceOfSatisfying(ChatApiException.class, exception -> {
				assertThat(exception.code()).isEqualTo("duplicate_run");
				assertThat(exception.runStatus()).isEqualTo("SUCCEEDED");
			});
		assertThatThrownBy(() -> store.accept(TEST_ACCOUNT_ID, 0, conversationId, runId, true, "Synthetic changed"))
			.isInstanceOfSatisfying(ChatApiException.class, exception ->
					assertThat(exception.code()).isEqualTo("idempotency_conflict"));
		store.workerExited(run);
	}

	@Test
	void keepsTheConversationWorkerSlotUntilPhysicalExit() {
		UUID conversationId = UUID.randomUUID();
		ChatStore.AcceptedRun first = store.accept(TEST_ACCOUNT_ID, 0, conversationId, UUID.randomUUID(), true,
				"Synthetic active");
		assertThatThrownBy(() -> store.accept(TEST_ACCOUNT_ID, 0, conversationId, UUID.randomUUID(), false,
				"Synthetic concurrent"))
			.isInstanceOfSatisfying(ChatApiException.class, exception ->
					assertThat(exception.code()).isEqualTo("conversation_busy"));

		assertThat(store.succeed(first, "Synthetic answer")).isTrue();
		assertThat(store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId)).isTrue();
		assertThatThrownBy(() -> store.accept(TEST_ACCOUNT_ID, 0, conversationId, UUID.randomUUID(), false,
				"Synthetic before exit"))
			.isInstanceOfSatisfying(ChatApiException.class, exception ->
					assertThat(exception.code()).isEqualTo("conversation_busy"));

		store.workerExited(first);
		ChatStore.AcceptedRun next = store.accept(TEST_ACCOUNT_ID, 0, conversationId, UUID.randomUUID(), false,
				"Synthetic after exit");
		assertThat(next.history()).hasSize(1);
		store.fail(next, "cleanup");
		store.workerExited(next);
	}

	@Test
	void cancellationAndCompletionCompeteForOneTerminalState() {
		UUID canceledConversation = UUID.randomUUID();
		UUID canceledRun = UUID.randomUUID();
		ChatStore.AcceptedRun canceled = store.accept(TEST_ACCOUNT_ID, 0, canceledConversation, canceledRun, true,
				"Synthetic canceled");
		assertThat(store.cancel(TEST_ACCOUNT_ID, canceledConversation, canceledRun)).contains(RunStatus.CANCELLED);
		assertThat(store.succeed(canceled, "Late success")).isFalse();
		assertThat(store.history(TEST_ACCOUNT_ID, canceledConversation))
			.hasValueSatisfying(history -> assertThat(history).isEmpty());
		store.workerExited(canceled);

		UUID succeededConversation = UUID.randomUUID();
		UUID succeededRun = UUID.randomUUID();
		ChatStore.AcceptedRun succeeded = store.accept(TEST_ACCOUNT_ID, 0, succeededConversation, succeededRun, true,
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
		ChatStore.AcceptedRun run = store.accept(TEST_ACCOUNT_ID, 0, conversationId, UUID.randomUUID(), true,
				"Synthetic owned");

		assertThat(store.history(otherAccount, conversationId)).isEmpty();
		assertThat(store.cancel(otherAccount, conversationId, run.runId())).isEmpty();
		assertThatThrownBy(() -> store.accept(otherAccount, 0, conversationId, UUID.randomUUID(), false,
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
		ChatStore.AcceptedRun run = store.accept(TEST_ACCOUNT_ID, 0, conversationId, UUID.randomUUID(), true,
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
		ChatStore.AcceptedRun run = store.accept(TEST_ACCOUNT_ID, 0, conversationId, UUID.randomUUID(), true,
				"Synthetic interrupted");

		new RunRecovery(dataSource, Clock.systemUTC()).recoverInterruptedRuns();

		assertThat(store.status(TEST_ACCOUNT_ID, conversationId, run.runId())).contains(RunStatus.FAILED);
		assertThat(store.terminal(TEST_ACCOUNT_ID, conversationId, run.runId()))
			.contains(new ChatStore.RunTerminal(RunStatus.FAILED, "restart_before_dispatch"));
		assertThat(store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId)).isFalse();
		RecoveryMarker marker = jdbc.sql("""
				select recovered_at, worker_exited_at from chat_run where id = :runId
				""")
			.param("runId", run.runId())
			.query((rs, row) -> new RecoveryMarker(rs.getTimestamp("recovered_at") != null,
					rs.getTimestamp("worker_exited_at") != null))
			.single();
		assertThat(marker.recovered()).isTrue();
		assertThat(marker.workerExited()).isFalse();
	}

	@Test
	void recoveryCompletesExitBookkeepingForCommittedTerminalRuns() {
		UUID successConversation = UUID.randomUUID();
		ChatStore.AcceptedRun success = store.accept(TEST_ACCOUNT_ID, 0, successConversation,
				UUID.randomUUID(), true, "Synthetic terminal success");
		assertThat(store.succeed(success, "Committed answer")).isTrue();
		UUID cancelConversation = UUID.randomUUID();
		ChatStore.AcceptedRun cancelled = store.accept(TEST_ACCOUNT_ID, 0, cancelConversation,
				UUID.randomUUID(), true, "Synthetic terminal cancel");
		assertThat(store.cancel(TEST_ACCOUNT_ID, cancelConversation, cancelled.runId()))
			.contains(RunStatus.CANCELLED);
		UUID failureConversation = UUID.randomUUID();
		ChatStore.AcceptedRun failed = store.accept(TEST_ACCOUNT_ID, 0, failureConversation,
				UUID.randomUUID(), true, "Synthetic terminal failure");
		assertThat(store.fail(failed, "synthetic_failure")).isTrue();

		new RunRecovery(dataSource, Clock.systemUTC()).recoverInterruptedRuns();

		assertThat(store.status(TEST_ACCOUNT_ID, successConversation, success.runId()))
			.contains(RunStatus.SUCCEEDED);
		assertThat(store.history(TEST_ACCOUNT_ID, successConversation)).hasValueSatisfying(history ->
				assertThat(history).containsExactly(
						new ChatStore.TurnRecord("Synthetic terminal success", "Committed answer")));
		assertThat(store.status(TEST_ACCOUNT_ID, cancelConversation, cancelled.runId()))
			.contains(RunStatus.CANCELLED);
		assertThat(store.status(TEST_ACCOUNT_ID, failureConversation, failed.runId()))
			.contains(RunStatus.FAILED);
		assertThat(workerExited(success)).isFalse();
		assertThat(workerExited(cancelled)).isFalse();
		assertThat(workerExited(failed)).isFalse();
		assertThat(recoveredAt(success.runId())).isNotNull();
		assertThat(store.hasActiveExecution(TEST_ACCOUNT_ID, successConversation)).isFalse();
		assertThat(store.hasActiveExecution(TEST_ACCOUNT_ID, cancelConversation)).isFalse();
		assertThat(store.hasActiveExecution(TEST_ACCOUNT_ID, failureConversation)).isFalse();

		Timestamp firstRecovery = recoveredAt(success.runId());
		new RunRecovery(dataSource, Clock.systemUTC()).recoverInterruptedRuns();
		assertThat(recoveredAt(success.runId())).isEqualTo(firstRecovery);

		ChatStore.AcceptedRun nextSuccess = store.accept(TEST_ACCOUNT_ID, 0, successConversation,
				UUID.randomUUID(), false, "Synthetic after recovery");
		ChatStore.AcceptedRun nextCancel = store.accept(TEST_ACCOUNT_ID, 0, cancelConversation,
				UUID.randomUUID(), false, "Synthetic after cancel recovery");
		ChatStore.AcceptedRun nextFailure = store.accept(TEST_ACCOUNT_ID, 0, failureConversation,
				UUID.randomUUID(), false, "Synthetic after failure recovery");
		assertThat(store.succeed(nextSuccess, "Answer after recovery")).isTrue();
		store.workerExited(nextSuccess);
		store.fail(nextCancel, "cleanup");
		store.workerExited(nextCancel);
		store.fail(nextFailure, "cleanup");
		store.workerExited(nextFailure);
	}

	@Test
	void deleteFirstCancelsActiveRunAndRejectsLateSuccess() {
		UUID conversationId = UUID.randomUUID();
		ChatStore.AcceptedRun run = store.accept(TEST_ACCOUNT_ID, 0, conversationId, UUID.randomUUID(), true,
				"Synthetic delete first");

		conversations.delete(TEST_ACCOUNT_ID, conversationId);

		assertThat(store.status(TEST_ACCOUNT_ID, conversationId, run.runId())).contains(RunStatus.CANCELLED);
		assertThat(store.terminal(TEST_ACCOUNT_ID, conversationId, run.runId()))
			.contains(new ChatStore.RunTerminal(RunStatus.CANCELLED, "conversation_deleted"));
		assertThat(store.succeed(run, "Late answer")).isFalse();
		assertThat(count("chat_turn", conversationId)).isZero();
		assertThat(workerExited(run)).isFalse();
		assertThat(store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId)).isTrue();

		store.workerExited(run);
		assertThat(workerExited(run)).isTrue();
		assertThat(store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId)).isFalse();
	}

	@Test
	void successFirstThenDeleteRemovesCommittedTextButKeepsRun() {
		UUID conversationId = UUID.randomUUID();
		ChatStore.AcceptedRun run = store.accept(TEST_ACCOUNT_ID, 0, conversationId, UUID.randomUUID(), true,
				"Synthetic success first");
		assertThat(store.succeed(run, "Committed answer")).isTrue();
		store.workerExited(run);

		conversations.delete(TEST_ACCOUNT_ID, conversationId);

		assertThat(count("chat_turn", conversationId)).isZero();
		assertThat(store.status(TEST_ACCOUNT_ID, conversationId, run.runId())).contains(RunStatus.SUCCEEDED);
		ConversationMarker marker = jdbc.sql("""
				select title, deleted_at from conversation where id = :conversationId
				""")
			.param("conversationId", conversationId)
			.query((rs, row) -> new ConversationMarker(rs.getString("title"),
					rs.getTimestamp("deleted_at") != null))
			.single();
		assertThat(marker.title()).isNull();
		assertThat(marker.deleted()).isTrue();
	}

	@Test
	void revocationCancelsOnlyTheTargetAccountsActiveRun() {
		UUID otherAccount = createAccount("revocation-other");
		UUID targetConversation = UUID.randomUUID();
		UUID otherConversation = UUID.randomUUID();
		ChatStore.AcceptedRun target = store.accept(TEST_ACCOUNT_ID, 0, targetConversation, UUID.randomUUID(),
				true, "Synthetic target");
		ChatStore.AcceptedRun other = store.accept(otherAccount, 0, otherConversation, UUID.randomUUID(), true,
				"Synthetic other");

		assertThat(accountChatCoordinator.disable(TEST_USERNAME)).isTrue();

		assertThat(store.status(TEST_ACCOUNT_ID, targetConversation, target.runId()))
			.contains(RunStatus.CANCELLED);
		assertThat(store.status(otherAccount, otherConversation, other.runId())).contains(RunStatus.RUNNING);
		assertThat(store.succeed(target, "Late target answer")).isFalse();
		assertThat(count("chat_turn", targetConversation)).isZero();
		assertThat(workerExited(target)).isFalse();
		store.workerExited(target);
		store.fail(other, "cleanup");
		store.workerExited(other);
	}

	@Test
	void revocationBeforeAdmissionRejectsNewRun() {
		assertThat(accountChatCoordinator.disable(TEST_USERNAME)).isTrue();
		assertThatThrownBy(() -> store.accept(TEST_ACCOUNT_ID, 0, UUID.randomUUID(), UUID.randomUUID(), true,
				"Synthetic revoked admission"))
			.isInstanceOfSatisfying(ChatApiException.class, exception -> {
				assertThat(exception.code()).isEqualTo("account_revoked");
				assertThat(exception.status().value()).isEqualTo(401);
			});
	}

	@Test
	void successBeforeRevocationKeepsItsLegalTerminalStateAndTurn() {
		UUID conversationId = UUID.randomUUID();
		ChatStore.AcceptedRun run = store.accept(TEST_ACCOUNT_ID, 0, conversationId, UUID.randomUUID(), true,
				"Synthetic success before revocation");
		assertThat(store.succeed(run, "Committed answer")).isTrue();

		assertThat(accountChatCoordinator.disable(TEST_USERNAME)).isTrue();

		assertThat(store.status(TEST_ACCOUNT_ID, conversationId, run.runId())).contains(RunStatus.SUCCEEDED);
		assertThat(store.history(TEST_ACCOUNT_ID, conversationId)).hasValueSatisfying(history ->
				assertThat(history).containsExactly(
						new ChatStore.TurnRecord("Synthetic success before revocation", "Committed answer")));
		store.workerExited(run);
	}

	@Test
	void idempotencyFingerprintIncludesNewConversationSemantic() {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		ChatStore.AcceptedRun pending = store.accept(TEST_ACCOUNT_ID, 0, conversationId, runId, true,
				"Synthetic idempotent");

		assertThatThrownBy(() -> store.accept(TEST_ACCOUNT_ID, 0, conversationId, runId, true,
				"Synthetic idempotent"))
			.isInstanceOfSatisfying(ChatApiException.class, exception ->
					assertThat(exception.code()).isEqualTo("duplicate_run"));
		assertThatThrownBy(() -> store.accept(TEST_ACCOUNT_ID, 0, conversationId, runId, false,
				"Synthetic idempotent"))
			.isInstanceOfSatisfying(ChatApiException.class, exception ->
					assertThat(exception.code()).isEqualTo("idempotency_conflict"));
		assertThatThrownBy(() -> store.accept(TEST_ACCOUNT_ID, 0, conversationId, runId, true,
				"Synthetic changed"))
			.isInstanceOfSatisfying(ChatApiException.class, exception ->
					assertThat(exception.code()).isEqualTo("idempotency_conflict"));
		ChatStore restarted = new JdbcChatStore(jdbc, transactionManager, chatProperties, clock);
		assertThatThrownBy(() -> restarted.accept(TEST_ACCOUNT_ID, 0, conversationId, runId, true,
				"Synthetic idempotent"))
			.isInstanceOfSatisfying(ChatApiException.class, exception ->
					assertThat(exception.code()).isEqualTo("duplicate_run"));
		store.fail(pending, "cleanup");
		store.workerExited(pending);
	}

	@Test
	void databaseRejectsRunAndTurnOwnershipMismatches() {
		UUID otherAccount = createAccount("constraint-other");
		UUID conversationId = conversations.create(TEST_ACCOUNT_ID).id();
		UUID foreignRunId = UUID.randomUUID();
		assertThatThrownBy(() -> jdbc.sql("""
				insert into chat_run
					(id, conversation_id, account_id, account_version, request_fingerprint,
						status, started_at, instance_id)
				values (:id, :conversationId, :accountId, 0, :fingerprint, 'RUNNING', :now,
					:instanceId)
				""")
			.param("id", foreignRunId)
			.param("conversationId", conversationId)
			.param("accountId", otherAccount)
			.param("fingerprint", "a".repeat(64))
			.param("now", Timestamp.from(Instant.now()))
			.param("instanceId", ChatStore.UNBOUND_INSTANCE_ID)
			.update())
			.isInstanceOf(DataIntegrityViolationException.class);

		ChatStore.AcceptedRun run = store.accept(TEST_ACCOUNT_ID, 0, conversationId, UUID.randomUUID(), false,
				"Synthetic constraint owner");
		UUID otherConversation = conversations.create(otherAccount).id();
		assertThatThrownBy(() -> jdbc.sql("""
				insert into chat_turn
					(conversation_id, run_id, sequence, user_message, assistant_message, created_at)
				values (:conversationId, :runId, 1, 'Synthetic', 'Synthetic', :now)
				""")
			.param("conversationId", otherConversation)
			.param("runId", run.runId())
			.param("now", Timestamp.from(Instant.now()))
			.update())
			.isInstanceOf(DataIntegrityViolationException.class);
		store.fail(run, "cleanup");
		store.workerExited(run);
	}

	@Test
	void historySurvivesANewStoreInstance() {
		UUID conversationId = UUID.randomUUID();
		ChatStore.AcceptedRun run = store.accept(TEST_ACCOUNT_ID, 0, conversationId, UUID.randomUUID(), true,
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
						return store.accept(TEST_ACCOUNT_ID, 0, conversationId, UUID.randomUUID(), false,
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

	private UUID createAccount(String username) {
		UUID id = UUID.randomUUID();
		jdbc.sql("""
				insert into account
					(id, username, password_hash, enabled, session_version, created_at, updated_at)
				values (:id, :username, :hash, true, 0, :now, :now)
				""")
			.param("id", id)
			.param("username", username)
			.param("hash", TEST_PASSWORD_HASH)
			.param("now", Timestamp.from(Instant.now()))
			.update();
		return id;
	}

	private boolean workerExited(ChatStore.AcceptedRun run) {
		return jdbc.sql("select worker_exited_at is not null from chat_run where id = :runId")
			.param("runId", run.runId())
			.query(Boolean.class)
			.single();
	}

	private Timestamp recoveredAt(UUID runId) {
		return jdbc.sql("select recovered_at from chat_run where id = :runId")
			.param("runId", runId)
			.query(Timestamp.class)
			.single();
	}

	private record RecoveryMarker(boolean recovered, boolean workerExited) {
	}

	private record ConversationMarker(String title, boolean deleted) {
	}

}
