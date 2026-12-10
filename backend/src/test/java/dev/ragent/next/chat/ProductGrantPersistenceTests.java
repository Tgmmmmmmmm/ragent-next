package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import dev.ragent.next.chat.ChatModelClient.ChatModelRequest;
import dev.ragent.next.chat.ChatModelClient.DispatchProfile;
import dev.ragent.next.chat.ChatModelClient.Usage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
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
	}

	@Test
	void renewsWithoutResettingKnownUsageAndUsesTheCacheRateSnapshot() {
		provisionGrant(PRODUCT_GRANT, "product-budget", 4);
		ChatStore.AcceptedRun run = acceptLive("Synthetic product usage");
		ChatStore.DispatchAttempt attempt = store.prepareAttempt(run,
				new ChatModelRequest("Synthetic product usage", List.of()), liveProfile());
		store.dispatchStarted(attempt);

		assertThat(store.settleCompleted(attempt, new Usage(true, 100, 10, 80)))
			.isEqualTo(AttemptSettlement.KNOWN);
		assertThat(cost(attempt.id())).isEqualByComparingTo(new BigDecimal("0.000018480000"));

		maintenance.upsert(new ProductGrantMaintenanceService.GrantSpec(PRODUCT_GRANT,
				"product-budget", clock.instant().minusSeconds(5),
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
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("budget scope");
	}

	@Test
	void unknownReservationRequiresEvidenceAndAnomalyFreezeRequiresExplicitResume() {
		provisionGrant("product-unknown", "product-unknown-budget", 4);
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
		maintenance.changeState("product-unknown", "ACTIVE",
				"Investigation completed; cumulative usage remains reserved.");
		assertThat(grantState("product-unknown")).isEqualTo("ACTIVE");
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

	private record ResolutionRow(String usageState, String costState, BigDecimal actualCost,
			String resolution, String evidence, boolean hasEvidence) {
	}

	private static final String PRODUCT_GRANT = "product-integration";
}
