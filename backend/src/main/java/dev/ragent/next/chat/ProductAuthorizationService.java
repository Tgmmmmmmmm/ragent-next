package dev.ragent.next.chat;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class ProductAuthorizationService {

	private final JdbcClient jdbc;
	private final ChatMode mode;
	private final String grantKey;
	private final Clock clock;
	private final ChatProperties properties;

	public ProductAuthorizationService(JdbcClient jdbc, ChatModeProperties modeProperties,
			StubModelProperties stubProperties, LiveModelProperties liveProperties, ChatProperties properties,
			Clock clock) {
		this.jdbc = jdbc;
		this.mode = modeProperties.mode();
		this.properties = properties;
		this.grantKey = switch (mode) {
			case FAKE -> null;
			case STUB -> stubProperties.grantKey();
			case LIVE -> liveProperties.grantKey();
		};
		this.clock = clock;
	}

	public ChatStatusView status() {
		String provider = mode == ChatMode.LIVE
				? ProductLiveContract.PROVIDER_HOST : mode == ChatMode.STUB ? "stub-chat" : "local";
		String model = mode == ChatMode.LIVE
				? ProductLiveContract.MODEL : mode == ChatMode.STUB ? "deepseek-flash" : "deterministic-fake";
		String dataPolicy = switch (mode) {
			case FAKE -> "NONE";
			case STUB -> "SYNTHETIC_ONLY";
			case LIVE -> ProductLiveContract.DATA_POLICY;
		};
		if (mode == ChatMode.FAKE) {
			return new ChatStatusView(mode.name(), true, false, provider, model, dataPolicy,
					"NOT_APPLICABLE", null, null, null, 0, null, null, null, null, null, null,
					null, 0, "NOT_APPLICABLE");
		}
		Optional<GrantStatus> grant = loadGrant();
		if (grant.isEmpty()) {
			return new ChatStatusView(mode.name(), mode != ChatMode.LIVE,
					mode == ChatMode.LIVE, provider, model, dataPolicy, "MISSING", null, null, null,
					0, null, null, null, null, null, null, null, 0,
					mode == ChatMode.LIVE ? "UNCONFIRMED" : "NOT_APPLICABLE");
		}
		GrantStatus status = grant.get();
		Usage usage = loadUsage(status);
		BigDecimal available = status.maxCostUsd().subtract(usage.committedCost());
		int callsRemaining = status.maxCalls() - Math.toIntExact(Math.min(
				Integer.MAX_VALUE, usage.usedCalls()));
		String authorizationState = authorizationState(status, available, callsRemaining,
				productBudgetState());
		return new ChatStatusView(mode.name(), mode != ChatMode.LIVE,
				mode == ChatMode.LIVE, status.provider(), status.model(), status.dataPolicy(),
				authorizationState, status.validFrom(), status.expiresAt(), (long) status.maxCalls(),
				usage.usedCalls(), (long) status.maxInputTokensPerCall(),
				(long) status.maxOutputTokensPerCall(), status.deadlineMs(), status.maxCostUsd(),
				usage.settledCost(), usage.reservedCost(), available.max(BigDecimal.ZERO),
				usage.unknownReservations(),
				mode == ChatMode.LIVE ? "UNCONFIRMED" : "NOT_APPLICABLE");
	}

	void requireProductLiveReady() {
		if (mode != ChatMode.LIVE) {
			return;
		}
		GrantStatus grant = loadGrant()
			.orElseThrow(() -> new IllegalStateException(
					"Product Live grant does not exist"));
		Usage usage = loadUsage(grant);
		BigDecimal available = grant.maxCostUsd().subtract(usage.committedCost());
		int callsRemaining = grant.maxCalls() - Math.toIntExact(Math.min(
				Integer.MAX_VALUE, usage.usedCalls()));
		if (!"ACTIVE".equals(authorizationState(grant, available, callsRemaining,
				productBudgetState()))) {
			throw new IllegalStateException(
					"Product Live requires an active, unexpired product grant with available budget");
		}
		if (!ProductLiveContract.ENVIRONMENT.equals(grant.environment())
				|| !ProductLiveContract.DATA_POLICY.equals(grant.dataPolicy())) {
			throw new IllegalStateException("Product Live grant data policy is invalid");
		}
		if (!ProductLiveContract.PROVIDER_HOST.equals(grant.provider())
				|| !ProductLiveContract.MODEL.equals(grant.model())
				|| grant.deadlineMs() != properties.deadline().toMillis()
				|| grant.maxInputTokensPerCall() != properties.maxInputTokens()
				|| grant.maxOutputTokensPerCall() != properties.maxOutputTokens()) {
			throw new IllegalStateException(
					"Product Live grant target, model or resource limits are invalid");
		}
	}

	private Optional<GrantStatus> loadGrant() {
		if (grantKey == null || grantKey.isBlank()) {
			return Optional.empty();
		}
		return jdbc.sql("""
				select id, environment, data_policy, provider, model, state, valid_from, expires_at,
					deadline_ms, budget_scope, max_calls, max_input_tokens_per_call,
					max_output_tokens_per_call, max_cost_usd, cache_hit_input_usd_per_token,
					cache_miss_input_usd_per_token, output_usd_per_token
				from live_grant
				where grant_key = :grantKey
				""")
			.param("grantKey", grantKey)
			.query((rs, row) -> new GrantStatus(rs.getObject("id", java.util.UUID.class),
					rs.getString("environment"), rs.getString("data_policy"),
					rs.getString("provider"), rs.getString("model"), rs.getString("state"),
					rs.getTimestamp("valid_from").toInstant(),
					rs.getTimestamp("expires_at").toInstant(), rs.getLong("deadline_ms"),
					rs.getString("budget_scope"), rs.getInt("max_calls"),
					rs.getInt("max_input_tokens_per_call"),
					rs.getInt("max_output_tokens_per_call"), rs.getBigDecimal("max_cost_usd"),
					rs.getBigDecimal("cache_hit_input_usd_per_token"),
					rs.getBigDecimal("cache_miss_input_usd_per_token"),
					rs.getBigDecimal("output_usd_per_token")))
			.optional();
	}

	private Usage loadUsage(GrantStatus grant) {
		boolean product = ProductLiveContract.ENVIRONMENT.equals(grant.environment());
		return jdbc.sql("""
				select count(*) as used_calls,
					coalesce(sum(case when a.cost_state = 'KNOWN' then a.actual_cost_usd else 0 end), 0)
						as settled_cost,
					coalesce(sum(case when a.cost_state = 'UNKNOWN' then a.reserved_cost_usd else 0 end), 0)
						as reserved_cost,
					count(*) filter (where a.usage_state = 'UNKNOWN') as unknown_reservations
				from model_attempt a
				join live_grant g on g.id = a.grant_id
				where (:product and g.environment = 'PRODUCT') or (not :product and a.grant_id = :grantId)
				""")
			.param("product", product)
			.param("grantId", grant.id())
			.query((rs, row) -> new Usage(rs.getLong("used_calls"),
					rs.getBigDecimal("settled_cost"), rs.getBigDecimal("reserved_cost"),
					rs.getLong("unknown_reservations")))
			.single();
	}

	private String authorizationState(GrantStatus grant, BigDecimal available, int callsRemaining,
			String productBudgetState) {
		if (ProductLiveContract.ENVIRONMENT.equals(grant.environment())
				&& !"NORMAL".equals(productBudgetState)) {
			return "FROZEN";
		}
		if ("REVOKED".equals(grant.state())) {
			return "REVOKED";
		}
		if ("FROZEN".equals(grant.state())) {
			return "FROZEN";
		}
		Instant now = clock.instant();
		if (now.isBefore(grant.validFrom())) {
			return "NOT_ACTIVE";
		}
		if (!now.isBefore(grant.expiresAt())) {
			return "EXPIRED";
		}
		if (callsRemaining <= 0 || available.signum() <= 0) {
			return "EXHAUSTED";
		}
		if (mode == ChatMode.LIVE
				&& (grant.cacheHitInputUsdPerToken()
					.compareTo(ProductLiveContract.PEAK_CACHE_HIT_INPUT_USD_PER_TOKEN) < 0
					|| grant.cacheMissInputUsdPerToken()
						.compareTo(ProductLiveContract.PEAK_CACHE_MISS_INPUT_USD_PER_TOKEN) < 0
					|| grant.outputUsdPerToken()
						.compareTo(ProductLiveContract.PEAK_OUTPUT_USD_PER_TOKEN) < 0)) {
			return "INVALID_RATES";
		}
		return "ACTIVE";
	}

	private String productBudgetState() {
		return jdbc.sql("select state from product_budget_guard where id = 1")
			.query(String.class)
			.single();
	}

	private record GrantStatus(java.util.UUID id, String environment, String dataPolicy,
			String provider, String model, String state, Instant validFrom, Instant expiresAt,
			long deadlineMs, String budgetScope, int maxCalls, int maxInputTokensPerCall,
			int maxOutputTokensPerCall, BigDecimal maxCostUsd,
			BigDecimal cacheHitInputUsdPerToken, BigDecimal cacheMissInputUsdPerToken,
			BigDecimal outputUsdPerToken) {
	}

	private record Usage(long usedCalls, BigDecimal settledCost, BigDecimal reservedCost,
			long unknownReservations) {

		BigDecimal committedCost() {
			return settledCost.add(reservedCost);
		}
	}
}
