package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import dev.ragent.next.application.AccountChatCoordinator;
import dev.ragent.next.chat.ChatModelClient.ChatModelRequest;
import dev.ragent.next.chat.ChatModelClient.DispatchProfile;
import dev.ragent.next.chat.ChatModelClient.Usage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

@SpringBootTest
class PersistentBudgetTests extends PostgresIntegrationTest {

	private static final BigDecimal INPUT_RATE = new BigDecimal("0.000001");
	private static final BigDecimal OUTPUT_RATE = new BigDecimal("0.000002");

	@Autowired
	private ChatStore store;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private DataSource dataSource;

	@Autowired
	private PlatformTransactionManager transactionManager;

	@Autowired
	private ChatProperties properties;

	@Autowired
	private Clock clock;

	@Autowired
	private AccountChatCoordinator accountChatCoordinator;

	@BeforeEach
	void clearGrants() {
		jdbc.sql("delete from live_grant").update();
	}

	@Test
	void persistsOneAttemptWithAtomicReservationAndRateSnapshot() {
		UUID grantId = insertGrant("persistent-reservation", "ACTIVE",
				clock.instant().minusSeconds(1), clock.instant().plus(Duration.ofMinutes(10)), 2, 32768,
				4096, new BigDecimal("1.000000000000"));
		ChatStore.AcceptedRun run = accept("Synthetic reservation");

		ChatStore.DispatchAttempt attempt = store.prepareAttempt(run, request("Synthetic reservation"),
				profile("persistent-reservation"));

		AttemptRow row = attempt(attempt.id());
		assertThat(row.action()).isEqualTo("POSSIBLY_DISPATCHED");
		assertThat(row.dispatchStartedAt()).isNull();
		assertThat(row.providerResult()).isNull();
		assertThat(row.usageState()).isEqualTo("UNKNOWN");
		assertThat(row.costState()).isEqualTo("UNKNOWN");
		assertThat(row.reservedInputTokens()).isPositive();
		assertThat(row.reservedOutputTokens()).isEqualTo(4096);
		assertThat(row.reservedCost()).isPositive();
		assertThat(row.inputRate()).isEqualByComparingTo(INPUT_RATE);
		assertThat(row.outputRate()).isEqualByComparingTo(OUTPUT_RATE);
		assertThat(row.grantId()).isEqualTo(grantId);

		assertThatThrownBy(() -> store.prepareAttempt(run, request("Synthetic reservation"),
				profile("persistent-reservation")))
			.isInstanceOfSatisfying(ChatApiException.class, exception ->
					assertThat(exception.code()).isEqualTo("attempt_already_recorded"));
		assertThatThrownBy(() -> duplicateAttempt(run, grantId))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void fakeAttemptIsPersistedWithoutConsumingOrCreatingAGrant() {
		ChatStore.AcceptedRun run = store.accept(TEST_ACCOUNT_ID, 0, UUID.randomUUID(),
				UUID.randomUUID(), true, "Synthetic fake attempt",
				new ChatStore.InstanceOwnership(ChatStore.UNBOUND_INSTANCE_ID, false),
				new ChatStore.ContextPolicy(ChatMode.FAKE, "", properties.maxInputTokens()));
		ChatStore.DispatchAttempt attempt = store.prepareAttempt(run,
				request("Synthetic fake attempt"),
				new DispatchProfile(ChatMode.FAKE, null, "local", "deterministic-fake", ""));

		AttemptRow row = attempt(attempt.id());
		assertThat(row.grantId()).isNull();
		assertThat(row.usageState()).isEqualTo("NOT_APPLICABLE");
		assertThat(row.costState()).isEqualTo("NOT_APPLICABLE");
		assertThat(row.reservedCost()).isEqualByComparingTo(BigDecimal.ZERO);
		assertThat(jdbc.sql("select count(*) from live_grant").query(Integer.class).single()).isZero();
		assertThat(store.settleCompleted(attempt, Usage.unknown()))
			.isEqualTo(AttemptSettlement.NOT_APPLICABLE);
		assertThat(attempt(attempt.id()).providerResult()).isEqualTo("SUCCEEDED");
	}

	@Test
	void knownSettlementIsIdempotentAndKeepsTheAttemptRateSnapshot() {
		insertGrant("known-settlement", "ACTIVE",
				clock.instant().minusSeconds(1), clock.instant().plus(Duration.ofMinutes(10)), 2, 32768,
				4096, new BigDecimal("1.000000000000"));
		ChatStore.AcceptedRun run = accept("Synthetic known settlement");
		ChatStore.DispatchAttempt attempt = store.prepareAttempt(run, request("Synthetic known settlement"),
				profile("known-settlement"));
		store.dispatchStarted(attempt);

		assertThat(store.settleCompleted(attempt, new Usage(true, 11, 2)))
			.isEqualTo(AttemptSettlement.KNOWN);
		AttemptRow first = attempt(attempt.id());
		assertThat(first.action()).isEqualTo("FINISHED");
		assertThat(first.dispatchStartedAt()).isNotNull();
		assertThat(first.providerResult()).isEqualTo("SUCCEEDED");
		assertThat(first.usageState()).isEqualTo("KNOWN");
		assertThat(first.costState()).isEqualTo("KNOWN");
		assertThat(first.inputTokens()).isEqualTo(11);
		assertThat(first.outputTokens()).isEqualTo(2);
		assertThat(first.actualCost()).isEqualByComparingTo(new BigDecimal("0.000015000000"));
		assertThat(first.reservedCost()).isGreaterThan(first.actualCost());
		assertThat(first.settledAt()).isNotNull();

		assertThat(store.settleCompleted(attempt, new Usage(true, 12, 3)))
			.isEqualTo(AttemptSettlement.ALREADY_SETTLED);
		AttemptRow repeated = attempt(attempt.id());
		assertThat(repeated.inputTokens()).isEqualTo(11);
		assertThat(repeated.outputTokens()).isEqualTo(2);
		assertThat(repeated.actualCost()).isEqualByComparingTo(first.actualCost());
		assertThat(repeated.settledAt()).isEqualTo(first.settledAt());
	}

	@Test
	void unknownUsageRetainsTheReservationAndStillAllowsASecondBoundedCall() {
		insertGrant("unknown-retained", "ACTIVE",
				clock.instant().minusSeconds(1), clock.instant().plus(Duration.ofMinutes(10)), 2, 32768,
				4096, new BigDecimal("1.000000000000"));
		ChatStore.AcceptedRun first = accept("Synthetic unknown reservation");
		ChatStore.DispatchAttempt firstAttempt = store.prepareAttempt(first,
				request("Synthetic unknown reservation"), profile("unknown-retained"));
		assertThat(store.settleCompleted(firstAttempt, Usage.unknown()))
			.isEqualTo(AttemptSettlement.UNKNOWN_RETAINED);
		AttemptRow unknown = attempt(firstAttempt.id());
		assertThat(unknown.providerResult()).isEqualTo("SUCCEEDED");
		assertThat(unknown.usageState()).isEqualTo("UNKNOWN");
		assertThat(unknown.costState()).isEqualTo("UNKNOWN");
		assertThat(unknown.actualCost()).isNull();
		assertThat(unknown.reservedCost()).isPositive();
		assertThat(unknown.settledAt()).isNotNull();

		ChatStore.AcceptedRun second = acceptNext("Synthetic second bounded call");
		ChatStore.DispatchAttempt secondAttempt = store.prepareAttempt(second,
				request("Synthetic second bounded call"), profile("unknown-retained"));
		assertThat(secondAttempt.id()).isNotEqualTo(firstAttempt.id());
	}

	@Test
	void exhaustedUnknownReservationRejectsTheNextDispatchWithoutCreatingAnAttempt() {
		insertGrant("unknown-exhausted", "ACTIVE",
				clock.instant().minusSeconds(1), clock.instant().plus(Duration.ofMinutes(10)), 1, 32768,
				4096, new BigDecimal("1.000000000000"));
		ChatStore.AcceptedRun first = accept("Synthetic consume only slot");
		ChatStore.DispatchAttempt attempt = store.prepareAttempt(first,
				request("Synthetic consume only slot"), profile("unknown-exhausted"));
		store.settleCompleted(attempt, Usage.unknown());

		stubConversations().delete(TEST_ACCOUNT_ID, first.conversationId());
		ChatStore.AcceptedRun second = store.accept(TEST_ACCOUNT_ID, 0, UUID.randomUUID(),
				UUID.randomUUID(), true, "Synthetic rejected by budget",
				new ChatStore.InstanceOwnership(ChatStore.UNBOUND_INSTANCE_ID, false),
				contextPolicy());
		assertThatThrownBy(() -> store.prepareAttempt(second,
				request("Synthetic rejected by budget"), profile("unknown-exhausted")))
			.isInstanceOfSatisfying(ChatApiException.class, exception -> {
				assertThat(exception.code()).isEqualTo("budget_exhausted");
				assertThat(exception.status().value()).isEqualTo(409);
			});
		assertThat(attemptsForRun(second.runId())).isZero();
	}

	@Test
	void revokedAndExpiredGrantsRejectDispatchBeforeAttemptCreation() {
		insertGrant("revoked-grant", "REVOKED",
				clock.instant().minusSeconds(1), clock.instant().plus(Duration.ofMinutes(10)), 1, 32768,
				4096, new BigDecimal("1.000000000000"));
		ChatStore.AcceptedRun revoked = accept("Synthetic revoked grant");
		assertThatThrownBy(() -> store.prepareAttempt(revoked,
				request("Synthetic revoked grant"), profile("revoked-grant")))
			.isInstanceOfSatisfying(ChatApiException.class, exception ->
					assertThat(exception.code()).isEqualTo("grant_revoked"));
		assertThat(attemptsForRun(revoked.runId())).isZero();

		insertGrant("expired-grant", "ACTIVE",
				clock.instant().minus(Duration.ofMinutes(10)), clock.instant().minusSeconds(1), 1, 32768,
				4096, new BigDecimal("1.000000000000"));
		ChatStore.AcceptedRun expired = acceptNext("Synthetic expired grant");
		assertThatThrownBy(() -> store.prepareAttempt(expired,
				request("Synthetic expired grant"), profile("expired-grant")))
			.isInstanceOfSatisfying(ChatApiException.class, exception ->
					assertThat(exception.code()).isEqualTo("grant_expired"));
		assertThat(attemptsForRun(expired.runId())).isZero();
	}

	@Test
	void cancellationAccountRevocationAndDeletionWinBeforeAttemptCreation() {
		insertGrant("lifecycle-competition", "ACTIVE",
				clock.instant().minusSeconds(1), clock.instant().plus(Duration.ofMinutes(10)), 4, 32768,
				4096, new BigDecimal("1.000000000000"));
		ChatStore.AcceptedRun cancelled = accept("Synthetic cancel before dispatch");
		assertThat(store.cancel(TEST_ACCOUNT_ID, cancelled.conversationId(), cancelled.runId()))
			.contains(RunStatus.CANCELLED);
		assertThatThrownBy(() -> store.prepareAttempt(cancelled,
				request("Synthetic cancel before dispatch"), profile("lifecycle-competition")))
			.isInstanceOfSatisfying(ChatApiException.class, exception ->
					assertThat(exception.code()).isEqualTo("dispatch_not_allowed"));
		assertThat(attemptsForRun(cancelled.runId())).isZero();
		store.workerExited(cancelled);

		ChatStore.AcceptedRun deleted = store.accept(TEST_ACCOUNT_ID, 0, UUID.randomUUID(),
				UUID.randomUUID(), true, "Synthetic delete before dispatch",
				new ChatStore.InstanceOwnership(ChatStore.UNBOUND_INSTANCE_ID, false),
				contextPolicy());
		stubConversations().delete(TEST_ACCOUNT_ID, deleted.conversationId());
		assertThatThrownBy(() -> store.prepareAttempt(deleted,
				request("Synthetic delete before dispatch"), profile("lifecycle-competition")))
			.isInstanceOfSatisfying(ChatApiException.class, exception ->
					assertThat(exception.code()).isEqualTo("dispatch_not_allowed"));
		assertThat(attemptsForRun(deleted.runId())).isZero();

		ChatStore.AcceptedRun revoked = store.accept(TEST_ACCOUNT_ID, 0, UUID.randomUUID(),
				UUID.randomUUID(), true, "Synthetic account revoke before dispatch",
				new ChatStore.InstanceOwnership(ChatStore.UNBOUND_INSTANCE_ID, false),
				contextPolicy());
		assertThat(accountChatCoordinator.disable(TEST_USERNAME)).isTrue();
		assertThatThrownBy(() -> store.prepareAttempt(revoked,
				request("Synthetic account revoke before dispatch"), profile("lifecycle-competition")))
			.isInstanceOfSatisfying(ChatApiException.class, exception ->
					assertThat(exception.code()).isEqualTo("account_revoked"));
		assertThat(attemptsForRun(revoked.runId())).isZero();
	}

	@Test
	void usageOutsideTheReservationIsRecordedAndFreezesTheGrant() {
		UUID grantId = insertGrant("over-reservation", "ACTIVE",
				clock.instant().minusSeconds(1), clock.instant().plus(Duration.ofMinutes(10)), 2, 32768,
				4096, new BigDecimal("1.000000000000"));
		ChatStore.AcceptedRun run = accept("Synthetic over reservation");
		ChatStore.DispatchAttempt attempt = store.prepareAttempt(run,
				request("Synthetic over reservation"), profile("over-reservation"));

		assertThat(store.settleCompleted(attempt, new Usage(true, 11, 5000)))
			.isEqualTo(AttemptSettlement.OUTSIDE_RESERVATION);
		AttemptRow row = attempt(attempt.id());
		assertThat(row.usageState()).isEqualTo("KNOWN");
		assertThat(row.costState()).isEqualTo("KNOWN");
		assertThat(row.actualCost()).isGreaterThan(row.reservedCost());
		assertThat(row.providerFailureCode()).isEqualTo("usage_over_reservation");
		assertThat(jdbc.sql("select state from live_grant where id = :id")
			.param("id", grantId)
			.query(String.class)
			.single()).isEqualTo("FROZEN");

		ChatStore.AcceptedRun next = acceptNext("Synthetic after frozen grant");
		assertThatThrownBy(() -> store.prepareAttempt(next,
				request("Synthetic after frozen grant"), profile("over-reservation")))
			.isInstanceOfSatisfying(ChatApiException.class, exception ->
					assertThat(exception.code()).isEqualTo("grant_revoked"));
	}

	@Test
	void restartRecoveryMarksAPossibleDispatchUnknownAndRetainsItsReservation() {
		insertGrant("restart-attempt", "ACTIVE",
				clock.instant().minusSeconds(1), clock.instant().plus(Duration.ofMinutes(10)), 2, 32768,
				4096, new BigDecimal("1.000000000000"));
		ChatStore.AcceptedRun run = accept("Synthetic restart after attempt");
		ChatStore.DispatchAttempt attempt = store.prepareAttempt(run,
				request("Synthetic restart after attempt"), profile("restart-attempt"));
		store.dispatchStarted(attempt);
		BigDecimal reserved = attempt(attempt.id()).reservedCost();

		new RunRecovery(dataSource, Clock.systemUTC()).recoverInterruptedRuns();

		assertThat(store.terminal(TEST_ACCOUNT_ID, run.conversationId(), run.runId()))
			.contains(new ChatStore.RunTerminal(RunStatus.FAILED,
					"restart_after_possible_dispatch"));
		AttemptRow recovered = attempt(attempt.id());
		assertThat(recovered.action()).isEqualTo("FINISHED");
		assertThat(recovered.providerResult()).isEqualTo("UNKNOWN");
		assertThat(recovered.usageState()).isEqualTo("UNKNOWN");
		assertThat(recovered.costState()).isEqualTo("UNKNOWN");
		assertThat(recovered.reservedCost()).isEqualByComparingTo(reserved);
		assertThat(recovered.settledAt()).isNotNull();

		Timestamp firstRecovery = recoveredAt(run.runId());
		new RunRecovery(dataSource, Clock.systemUTC()).recoverInterruptedRuns();
		assertThat(recoveredAt(run.runId())).isEqualTo(firstRecovery);
		assertThat(attempt(attempt.id()).providerResult()).isEqualTo("UNKNOWN");
	}

	private ChatStore.AcceptedRun accept(String message) {
		ChatStore.AcceptedRun run = store.accept(TEST_ACCOUNT_ID, 0, UUID.randomUUID(),
				UUID.randomUUID(), true, message,
				new ChatStore.InstanceOwnership(ChatStore.UNBOUND_INSTANCE_ID, false),
				contextPolicy());
		activeRun.set(run);
		return run;
	}

	private ChatStore.AcceptedRun acceptNext(String message) {
		ChatStore.AcceptedRun active = activeRun.get();
		if (active == null) {
			throw new IllegalStateException("No active synthetic conversation");
		}
		if (store.isRunning(active)) {
			store.fail(active, "synthetic_cleanup");
		}
		store.workerExited(active);
		ChatStore.AcceptedRun run = store.accept(TEST_ACCOUNT_ID, 0, active.conversationId(),
				UUID.randomUUID(), false, message,
				new ChatStore.InstanceOwnership(ChatStore.UNBOUND_INSTANCE_ID, false),
				contextPolicy());
		activeRun.set(run);
		return run;
	}

	private final ThreadLocal<ChatStore.AcceptedRun> activeRun = new ThreadLocal<>();

	private ChatModelRequest request(String message) {
		return new ChatModelRequest(message, List.of());
	}

	private DispatchProfile profile(String grantKey) {
		return new DispatchProfile(ChatMode.STUB, grantKey, "stub-chat", "deepseek-flash",
				"Synthetic system prompt.", properties.deadline(), "SYNTHETIC_ONLY");
	}

	private ChatStore.ContextPolicy contextPolicy() {
		return new ChatStore.ContextPolicy(ChatMode.STUB, "Synthetic system prompt.",
				properties.maxInputTokens());
	}

	private ConversationService stubConversations() {
		return new ConversationService(jdbc, transactionManager, properties, clock,
				new ChatModeProperties(ChatMode.STUB, "Synthetic system prompt."));
	}

	private UUID insertGrant(String key, String state, Instant validFrom, Instant expiresAt,
			int maxCalls, int maxInputTokens, int maxOutputTokens, BigDecimal maxCost) {
		UUID id = UUID.randomUUID();
		Timestamp now = Timestamp.from(clock.instant());
		jdbc.sql("""
				insert into live_grant
					(id, grant_key, environment, provider, model, data_policy, state,
						valid_from, expires_at, max_calls, max_input_tokens_per_call,
						max_output_tokens_per_call, max_cost_usd, input_usd_per_token,
						output_usd_per_token, deadline_ms, budget_scope,
						cache_hit_input_usd_per_token, cache_miss_input_usd_per_token,
						created_at, updated_at)
				values (:id, :grantKey, 'STUB_SYNTHETIC', 'stub-chat', 'deepseek-flash',
					'SYNTHETIC_ONLY', :state, :validFrom, :expiresAt, :maxCalls,
					:maxInputTokens, :maxOutputTokens, :maxCost, :inputRate, :outputRate,
					:deadlineMs, :grantKey, :inputRate, :inputRate, :now, :now)
				""")
			.param("id", id)
			.param("grantKey", key)
			.param("state", state)
			.param("validFrom", Timestamp.from(validFrom))
			.param("expiresAt", Timestamp.from(expiresAt))
			.param("maxCalls", maxCalls)
			.param("maxInputTokens", maxInputTokens)
			.param("maxOutputTokens", maxOutputTokens)
			.param("maxCost", maxCost)
			.param("inputRate", INPUT_RATE)
			.param("outputRate", OUTPUT_RATE)
			.param("deadlineMs", properties.deadline().toMillis())
			.param("now", now)
			.update();
		return id;
	}

	private AttemptRow attempt(UUID attemptId) {
		return jdbc.sql("""
				select grant_id, dispatch_state, dispatch_started_at, provider_result,
					provider_failure_code, usage_state, cost_state, reserved_input_tokens,
					reserved_output_tokens, reserved_cost_usd, input_tokens, output_tokens,
					actual_cost_usd, input_usd_per_token, output_usd_per_token, settled_at
				from model_attempt
				where id = :id
				""")
			.param("id", attemptId)
			.query((rs, row) -> new AttemptRow(rs.getObject("grant_id", UUID.class),
					rs.getString("dispatch_state"),
					rs.getTimestamp("dispatch_started_at") == null ? null
							: rs.getTimestamp("dispatch_started_at").toInstant(),
					rs.getString("provider_result"), rs.getString("provider_failure_code"),
					rs.getString("usage_state"), rs.getString("cost_state"),
					rs.getLong("reserved_input_tokens"), rs.getInt("reserved_output_tokens"),
					rs.getBigDecimal("reserved_cost_usd"),
					rs.getObject("input_tokens") == null ? null : rs.getLong("input_tokens"),
					rs.getObject("output_tokens") == null ? null : rs.getInt("output_tokens"),
					rs.getBigDecimal("actual_cost_usd"), rs.getBigDecimal("input_usd_per_token"),
					rs.getBigDecimal("output_usd_per_token"),
					rs.getTimestamp("settled_at") == null ? null
							: rs.getTimestamp("settled_at").toInstant()))
			.single();
	}

	private int attemptsForRun(UUID runId) {
		return jdbc.sql("select count(*) from model_attempt where run_id = :runId")
			.param("runId", runId)
			.query(Integer.class)
			.single();
	}

	private int duplicateAttempt(ChatStore.AcceptedRun run, UUID grantId) {
		Timestamp now = Timestamp.from(clock.instant());
		return jdbc.sql("""
				insert into model_attempt
					(id, run_id, grant_id, mode, provider, model, dispatch_state,
						possible_dispatch_at, usage_state, cost_state, reserved_input_tokens,
						reserved_output_tokens, reserved_cost_usd, input_usd_per_token,
						output_usd_per_token, cache_hit_input_usd_per_token,
						cache_miss_input_usd_per_token, created_at, updated_at)
				values (:id, :runId, :grantId, 'STUB', 'stub-chat', 'deepseek-flash',
					'POSSIBLY_DISPATCHED', :now, 'UNKNOWN', 'UNKNOWN', 1, 1, 0.000010000000,
					:inputRate, :outputRate, :inputRate, :inputRate, :now, :now)
				""")
			.param("id", UUID.randomUUID())
			.param("runId", run.runId())
			.param("grantId", grantId)
			.param("now", now)
			.param("inputRate", INPUT_RATE)
			.param("outputRate", OUTPUT_RATE)
			.update();
	}

	private Timestamp recoveredAt(UUID runId) {
		return jdbc.sql("select recovered_at from chat_run where id = :runId")
			.param("runId", runId)
			.query(Timestamp.class)
			.single();
	}

	private record AttemptRow(UUID grantId, String action, Instant dispatchStartedAt,
			String providerResult, String providerFailureCode, String usageState, String costState,
			long reservedInputTokens, int reservedOutputTokens, BigDecimal reservedCost,
			Long inputTokens, Integer outputTokens, BigDecimal actualCost, BigDecimal inputRate,
			BigDecimal outputRate, Instant settledAt) {
	}
}
