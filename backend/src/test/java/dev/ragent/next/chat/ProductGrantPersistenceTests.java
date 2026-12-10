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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import dev.ragent.next.chat.ChatModelClient.ChatModelRequest;
import dev.ragent.next.chat.ChatModelClient.DispatchProfile;
import dev.ragent.next.chat.ChatModelClient.Usage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest(properties = "app.chat.live.grant-key=product-integration")
class ProductGrantPersistenceTests extends PostgresIntegrationTest {

	@Autowired
	private ChatStore store;

	@Autowired
	private ProductGrantMaintenanceService maintenance;

	@Autowired
	private ChatProperties properties;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private Clock clock;

	@BeforeEach
	void clearGrants() {
		jdbc.sql("delete from live_grant").update();
		jdbc.sql("""
				update product_budget_guard
				set state = 'NORMAL', state_reason = null, review_note = null,
					reviewed_at = null, updated_at = now()
				where id = 1
				""").update();
	}

	@Test
	void renewsWithoutResettingKnownUsageAndUsesTheCacheRateSnapshot() {
		provisionGrant(PRODUCT_GRANT, ProductLiveContract.PRODUCT_BUDGET_SCOPE, 4);
		ChatStore.AcceptedRun run = acceptLive("Synthetic product usage");
		ChatStore.DispatchAttempt attempt = store.prepareAttempt(run,
				new ChatModelRequest("Synthetic product usage", List.of()), liveProfile());
		store.dispatchStarted(attempt);

		assertThat(store.settleCompleted(attempt, new Usage(true, 100, 10, 80)))
			.isEqualTo(AttemptSettlement.KNOWN);
		assertThat(cost(attempt.id())).isEqualByComparingTo(new BigDecimal("0.000018480000"));

		maintenance.upsert(new ProductGrantMaintenanceService.GrantSpec(PRODUCT_GRANT,
				ProductLiveContract.PRODUCT_BUDGET_SCOPE, clock.instant().minusSeconds(5),
				clock.instant().plus(Duration.ofHours(2)), 8, properties.maxInputTokens(),
				properties.maxOutputTokens(), properties.deadline().toMillis(),
				new BigDecimal("2.00")));

		ProductAuthorizationService authorization = new ProductAuthorizationService(jdbc,
				new ChatModeProperties(ChatMode.LIVE, "Chat system prompt."),
				null,
				new LiveModelProperties("", PRODUCT_GRANT, ProductLiveContract.EGRESS_MODE,
						Duration.ofSeconds(5), Duration.ofSeconds(120)),
				properties, clock);
		ChatStatusView status = authorization.status();
		assertThat(status.authorizationState()).isEqualTo("ACTIVE");
		assertThat(status.usedCalls()).isEqualTo(1);
		assertThat(status.estimatedSettledUsd()).isEqualByComparingTo("0.000018480000");
		assertThat(status.unreleasedReservationUsd()).isEqualByComparingTo("0");
		assertThat(status.actualProviderBill()).isEqualTo("UNCONFIRMED");
		assertThatThrownBy(() -> maintenance.upsert(new ProductGrantMaintenanceService.GrantSpec(
				PRODUCT_GRANT, "different-budget", clock.instant(),
				clock.instant().plus(Duration.ofHours(2)), 8, properties.maxInputTokens(),
				properties.maxOutputTokens(), properties.deadline().toMillis(),
				new BigDecimal("2.00"))))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("global budget scope");
	}

	@Test
	void unknownReservationRequiresEvidenceAndAnomalyFreezeRequiresExplicitResume() {
		provisionGrant("product-unknown", ProductLiveContract.PRODUCT_BUDGET_SCOPE, 4);
		ChatStore.AcceptedRun run = acceptLive("Synthetic unknown product usage");
		ChatStore.DispatchAttempt attempt = store.prepareAttempt(run,
				new ChatModelRequest("Synthetic unknown product usage", List.of()),
				liveProfile("product-unknown"));
		store.dispatchStarted(attempt);
		assertThat(store.settleCompleted(attempt, Usage.unknown()))
			.isEqualTo(AttemptSettlement.UNKNOWN_RETAINED);

		maintenance.resolveUnknownAttempt(ProductGrantMaintenanceService.UnknownResolution.released(
				attempt.id(), "Provider dashboard shows the request was rejected without billing."));
		assertThat(jdbc.sql("""
				select usage_state, cost_state, actual_cost_usd, resolution_state,
					resolution_note, resolved_at
				from model_attempt where id = :id
				""")
			.param("id", attempt.id())
			.query((rs, row) -> new ResolutionRow(rs.getString("usage_state"),
					rs.getString("cost_state"), rs.getBigDecimal("actual_cost_usd"),
					rs.getString("resolution_state"), rs.getString("resolution_note"),
					rs.getTimestamp("resolved_at") != null))
			.single())
			.satisfies(row -> {
				assertThat(row.usageState()).isEqualTo("KNOWN");
				assertThat(row.costState()).isEqualTo("KNOWN");
				assertThat(row.actualCost()).isEqualByComparingTo("0");
				assertThat(row.resolution()).isEqualTo("RELEASED_BY_EVIDENCE");
				assertThat(row.hasEvidence()).isTrue();
			});

		maintenance.changeState("product-unknown", "FROZEN", "Synthetic anomaly investigation.");
		assertThat(grantState("product-unknown")).isEqualTo("FROZEN");
		assertThatThrownBy(() -> maintenance.changeState("product-unknown", "ACTIVE",
				"Investigation completed; cumulative usage remains reserved."))
			.isInstanceOf(IllegalArgumentException.class);
		maintenance.resume("product-unknown",
				"Synthetic review confirmed cumulative usage remains reserved.");
		assertThat(grantState("product-unknown")).isEqualTo("ACTIVE");
	}

	@Test
	void replacementGrantSharesCumulativeCallsAndUnknownReservations() {
		provisionGrant("product-shared-a", ProductLiveContract.PRODUCT_BUDGET_SCOPE, 1);
		ChatStore.AcceptedRun first = acceptLive("Synthetic shared budget");
		ChatStore.DispatchAttempt firstAttempt = store.prepareAttempt(first,
				new ChatModelRequest("Synthetic shared budget", List.of()),
				liveProfile("product-shared-a"));
		store.settleCompleted(firstAttempt, Usage.unknown());
		maintenance.changeState("product-shared-a", "REVOKED",
				"Synthetic explicit grant switch.");

		provisionGrant("product-shared-b", ProductLiveContract.PRODUCT_BUDGET_SCOPE, 1);
		ChatStore.AcceptedRun second = acceptLive("Synthetic replacement grant");
		assertThatThrownBy(() -> store.prepareAttempt(second,
				new ChatModelRequest("Synthetic replacement grant", List.of()),
				liveProfile("product-shared-b")))
			.isInstanceOfSatisfying(ChatApiException.class, exception ->
					assertThat(exception.code()).isEqualTo("budget_exhausted"));
		assertThat(jdbc.sql("select count(*) from model_attempt where run_id = :runId")
			.param("runId", second.runId())
			.query(Integer.class)
			.single()).isZero();
		assertThat(jdbc.sql("select count(*) from model_attempt where usage_state = 'UNKNOWN'")
			.query(Integer.class)
			.single()).isEqualTo(1);
	}

	@Test
	void databaseRejectsAnySecondProductBudgetScope() {
		provisionGrant("product-scope-a", ProductLiveContract.PRODUCT_BUDGET_SCOPE, 2);
		assertThatThrownBy(() -> maintenance.upsert(new ProductGrantMaintenanceService.GrantSpec(
				"product-scope-b", "bypass-scope", clock.instant().minusSeconds(1),
				clock.instant().plus(Duration.ofHours(1)), 2, properties.maxInputTokens(),
				properties.maxOutputTokens(), properties.deadline().toMillis(),
				new BigDecimal("1.00"))))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("global budget scope");

		assertThatThrownBy(() -> insertRawProductGrant("product-scope-c", "bypass-scope", "FROZEN"))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void unresolvedGlobalAnomalyCannotBeBypassedBySwitchingGrants() {
		provisionGrant("product-anomaly-a", ProductLiveContract.PRODUCT_BUDGET_SCOPE, 2);
		ChatStore.AcceptedRun anomalous = acceptLive("Synthetic global anomaly");
		ChatStore.DispatchAttempt attempt = store.prepareAttempt(anomalous,
				new ChatModelRequest("Synthetic global anomaly", List.of()),
				liveProfile("product-anomaly-a"));
		assertThat(store.settleCompleted(attempt, new Usage(true, 11, 5000, 0)))
			.isEqualTo(AttemptSettlement.OUTSIDE_RESERVATION);
		assertThat(jdbc.sql("select state from product_budget_guard where id = 1")
			.query(String.class)
			.single()).isEqualTo("FROZEN");

		insertRawProductGrant("product-anomaly-b", ProductLiveContract.PRODUCT_BUDGET_SCOPE,
				"ACTIVE");
		ChatStore.AcceptedRun switched = acceptLive("Synthetic blocked replacement grant");
		assertThatThrownBy(() -> store.prepareAttempt(switched,
				new ChatModelRequest("Synthetic blocked replacement grant", List.of()),
				liveProfile("product-anomaly-b")))
			.isInstanceOfSatisfying(ChatApiException.class, exception ->
					assertThat(exception.code()).isEqualTo("product_budget_frozen"));
		assertThat(jdbc.sql("select count(*) from model_attempt where run_id = :runId")
			.param("runId", switched.runId())
			.query(Integer.class)
			.single()).isZero();
	}

	@Test
	void manualSettlementUsesTheOriginalReservationAndFreezesOnExcessUsage() {
		provisionGrant("product-manual", ProductLiveContract.PRODUCT_BUDGET_SCOPE, 2);
		ChatStore.AcceptedRun run = acceptLive("Synthetic manual settlement");
		ChatStore.DispatchAttempt attempt = store.prepareAttempt(run,
				new ChatModelRequest("Synthetic manual settlement", List.of()),
				liveProfile("product-manual"));
		store.settleCompleted(attempt, Usage.unknown());

		assertThatThrownBy(() -> maintenance.resolveUnknownAttempt(
				ProductGrantMaintenanceService.UnknownResolution.known(attempt.id(), 10, 1, 11,
						"Synthetic contradictory manual evidence.")))
			.isInstanceOf(IllegalArgumentException.class);
		assertThat(jdbc.sql("select usage_state from model_attempt where id = :id")
			.param("id", attempt.id())
			.query(String.class)
			.single()).isEqualTo("UNKNOWN");

		maintenance.resolveUnknownAttempt(ProductGrantMaintenanceService.UnknownResolution.known(
				attempt.id(), 100, 5000, 0, "Synthetic provider evidence beyond reservation."));
		ManualSettlement settlement = jdbc.sql("""
				select actual_cost_usd, reserved_cost_usd, anomaly_state, resolution_note
				from model_attempt where id = :id
				""")
			.param("id", attempt.id())
			.query((rs, row) -> new ManualSettlement(rs.getBigDecimal("actual_cost_usd"),
					rs.getBigDecimal("reserved_cost_usd"), rs.getString("anomaly_state"),
					rs.getString("resolution_note")))
			.single();
		assertThat(settlement.actualCost()).isGreaterThan(settlement.reservedCost());
		assertThat(settlement.anomalyState()).isEqualTo("UNRESOLVED");
		assertThat(settlement.evidence()).contains("not a supplier bill");
		assertThat(jdbc.sql("select state from product_budget_guard where id = 1")
			.query(String.class)
			.single()).isEqualTo("FROZEN");

		assertThat(maintenance.resolveUnknownAttempt(
				ProductGrantMaintenanceService.UnknownResolution.known(attempt.id(), 1, 1, 0,
						"Synthetic repeated command.")))
			.contains("already resolved");
		assertThatThrownBy(() -> maintenance.resume("product-manual",
				"Synthetic resume before anomaly resolution."))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("anomalies");

		maintenance.resolveProductAnomaly(attempt.id(),
				"Synthetic provider invoice reviewed; actual cost retained.");
		assertThat(jdbc.sql("select state from product_budget_guard where id = 1")
			.query(String.class)
			.single()).isEqualTo("NORMAL");
		maintenance.resume("product-manual",
				"Synthetic explicit post-anomaly authorization after fee review.");
		assertThat(grantState("product-manual")).isEqualTo("ACTIVE");
	}

	@Test
	void revokedGrantCannotUseOrdinaryResume() {
		provisionGrant("product-revoked", ProductLiveContract.PRODUCT_BUDGET_SCOPE, 2);
		maintenance.changeState("product-revoked", "REVOKED",
				"Synthetic permanent revocation.");
		assertThatThrownBy(() -> maintenance.resume("product-revoked",
				"Synthetic attempt to reactivate revoked grant."))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("revoked");
	}

	@Test
	void restoredFrozenGuardRequiresExplicitFeeReviewBeforeResumeOrReauthorization() {
		provisionGrant("product-restored", ProductLiveContract.PRODUCT_BUDGET_SCOPE, 2);
		jdbc.sql("""
				update live_grant set state = 'FROZEN',
					state_reason = 'Restored backup requires explicit fee and authorization review'
				where grant_key = 'product-restored'
				""").update();
		jdbc.sql("""
				update product_budget_guard set state = 'FROZEN',
					state_reason = 'Restored backup requires explicit fee and authorization review'
				where id = 1
				""").update();

		assertThatThrownBy(() -> maintenance.upsert(
				new ProductGrantMaintenanceService.GrantSpec("product-restored-new",
						ProductLiveContract.PRODUCT_BUDGET_SCOPE, clock.instant().minusSeconds(1),
						clock.instant().plus(Duration.ofHours(1)), 2,
						properties.maxInputTokens(), properties.maxOutputTokens(),
						properties.deadline().toMillis(), new BigDecimal("1.00"))))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("frozen");
		assertThatThrownBy(() -> maintenance.resume("product-restored",
				"Synthetic ordinary resume before fee review."))
			.isInstanceOf(IllegalStateException.class);

		maintenance.confirmProductBudgetReview(
				"Synthetic restore fee and authorization consistency review.");
		maintenance.resume("product-restored",
				"Synthetic explicit authorization after restore fee review.");
		assertThat(grantState("product-restored")).isEqualTo("ACTIVE");
	}

	@Test
	void concurrentProductReservationsSerializeOnTheGlobalBudget() throws Exception {
		provisionGrant("product-concurrent", ProductLiveContract.PRODUCT_BUDGET_SCOPE, 1);
		ChatStore.AcceptedRun first = acceptLive("Synthetic concurrent first");
		ChatStore.AcceptedRun second = acceptLive("Synthetic concurrent second");
		CountDownLatch start = new CountDownLatch(1);
		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			Future<String> firstResult = executor.submit(
					() -> prepareOutcome(start, first, "Synthetic concurrent first"));
			Future<String> secondResult = executor.submit(
					() -> prepareOutcome(start, second, "Synthetic concurrent second"));
			start.countDown();
			List<String> outcomes = List.of(
					firstResult.get(10, TimeUnit.SECONDS),
					secondResult.get(10, TimeUnit.SECONDS));
			assertThat(outcomes).containsExactlyInAnyOrder("PREPARED", "budget_exhausted");
			assertThat(jdbc.sql("select count(*) from model_attempt")
				.query(Integer.class)
				.single()).isEqualTo(1);
		}
		finally {
			executor.shutdownNow();
		}
	}

	private String prepareOutcome(CountDownLatch start, ChatStore.AcceptedRun run, String message)
			throws InterruptedException {
		start.await();
		try {
			store.prepareAttempt(run, new ChatModelRequest(message, List.of()),
					liveProfile("product-concurrent"));
			return "PREPARED";
		}
		catch (ChatApiException exception) {
			return exception.code();
		}
	}

	private void provisionGrant(String key, String scope, int maxCalls) {
		maintenance.upsert(new ProductGrantMaintenanceService.GrantSpec(key, scope,
				clock.instant().minusSeconds(5), clock.instant().plus(Duration.ofHours(1)),
				maxCalls, properties.maxInputTokens(), properties.maxOutputTokens(),
				properties.deadline().toMillis(),
				new BigDecimal("1.00")));
	}

	private ChatStore.AcceptedRun acceptLive(String message) {
		return store.accept(TEST_ACCOUNT_ID, 0, UUID.randomUUID(), UUID.randomUUID(), true,
				message, new ChatStore.InstanceOwnership(ChatStore.UNBOUND_INSTANCE_ID, false),
				new ChatStore.ContextPolicy(ChatMode.LIVE, "Chat system prompt.",
						properties.maxInputTokens()));
	}

	private DispatchProfile liveProfile() {
		return liveProfile(PRODUCT_GRANT);
	}

	private DispatchProfile liveProfile(String grantKey) {
		return new DispatchProfile(ChatMode.LIVE, grantKey, ProductLiveContract.PROVIDER_HOST,
				ProductLiveContract.MODEL, "Chat system prompt.", properties.deadline(),
				ProductLiveContract.DATA_POLICY);
	}

	private BigDecimal cost(UUID attemptId) {
		return jdbc.sql("select actual_cost_usd from model_attempt where id = :id")
			.param("id", attemptId)
			.query(BigDecimal.class)
			.single();
	}

	private String grantState(String key) {
		return jdbc.sql("select state from live_grant where grant_key = :key")
			.param("key", key)
			.query(String.class)
			.single();
	}

	private int insertRawProductGrant(String key, String scope, String state) {
		Timestamp now = Timestamp.from(clock.instant());
		return jdbc.sql("""
				insert into live_grant
					(id, grant_key, environment, provider, model, data_policy, state,
						valid_from, expires_at, max_calls, max_input_tokens_per_call,
						max_output_tokens_per_call, max_cost_usd, input_usd_per_token,
						output_usd_per_token, deadline_ms, budget_scope, rate_source,
						rate_verified_on, cache_hit_input_usd_per_token,
						cache_miss_input_usd_per_token, created_at, updated_at)
				values (:id, :grantKey, 'PRODUCT', :provider, :model, :dataPolicy, :state,
					:validFrom, :expiresAt, 2, :maxInput, :maxOutput, 1.00,
					:cacheMiss, :output, :deadline, :scope, :rateSource, CURRENT_DATE,
					:cacheHit, :cacheMiss, :now, :now)
				""")
			.param("id", UUID.randomUUID())
			.param("grantKey", key)
			.param("provider", ProductLiveContract.PROVIDER_HOST)
			.param("model", ProductLiveContract.MODEL)
			.param("dataPolicy", ProductLiveContract.DATA_POLICY)
			.param("state", state)
			.param("validFrom", Timestamp.from(clock.instant().minusSeconds(10)))
			.param("expiresAt", Timestamp.from(clock.instant().plusSeconds(3600)))
			.param("maxInput", properties.maxInputTokens())
			.param("maxOutput", properties.maxOutputTokens())
			.param("cacheHit", ProductLiveContract.PEAK_CACHE_HIT_INPUT_USD_PER_TOKEN)
			.param("cacheMiss", ProductLiveContract.PEAK_CACHE_MISS_INPUT_USD_PER_TOKEN)
			.param("output", ProductLiveContract.PEAK_OUTPUT_USD_PER_TOKEN)
			.param("deadline", properties.deadline().toMillis())
			.param("scope", scope)
			.param("rateSource", ProductLiveContract.RATE_SOURCE)
			.param("now", now)
			.update();
	}

	private record ResolutionRow(String usageState, String costState, BigDecimal actualCost,
			String resolution, String evidence, boolean hasEvidence) {
	}

	private record ManualSettlement(BigDecimal actualCost, BigDecimal reservedCost,
			String anomalyState, String evidence) {
	}

	private static final String PRODUCT_GRANT = "product-integration";
}
