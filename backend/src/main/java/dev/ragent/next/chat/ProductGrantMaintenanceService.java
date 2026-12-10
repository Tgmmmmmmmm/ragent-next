package dev.ragent.next.chat;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ProductGrantMaintenanceService {

	private final JdbcClient jdbc;
	private final TransactionTemplate transaction;
	private final Clock clock;
	private final ChatProperties chatProperties;

	public ProductGrantMaintenanceService(JdbcClient jdbc, PlatformTransactionManager transactionManager,
			Clock clock, ChatProperties chatProperties) {
		this.jdbc = jdbc;
		this.transaction = new TransactionTemplate(transactionManager);
		this.clock = clock;
		this.chatProperties = chatProperties;
	}

	public String upsert(GrantSpec spec) {
		return transaction.execute(status -> {
			validate(spec);
			Instant now = clock.instant();
			Optional<ExistingGrant> existing = lockGrant(spec.grantKey());
			if (existing.isPresent()) {
				if (!ProductLiveContract.ENVIRONMENT.equals(existing.get().environment())
						|| !spec.budgetScope().equals(existing.get().budgetScope())) {
					throw new IllegalStateException(
							"Existing grant environment or budget scope differs; refusing to reset its budget");
				}
				if (!"ACTIVE".equals(existing.get().state())) {
					throw new IllegalStateException(
							"Cannot renew a revoked or frozen grant; use the explicit resume command");
				}
				CommittedUsage usage = committedUsage(spec.budgetScope());
				if (usage.usedCalls() > spec.maxCalls()
						|| usage.committedCost().compareTo(spec.maxCostUsd()) > 0) {
					throw new IllegalStateException(
							"New limits are below already committed calls or cost");
				}
				jdbc.sql("""
						update live_grant
						set valid_from = :validFrom,
							expires_at = :expiresAt,
							max_calls = :maxCalls,
							max_input_tokens_per_call = :maxInputTokens,
							max_output_tokens_per_call = :maxOutputTokens,
							max_cost_usd = :maxCostUsd,
							deadline_ms = :deadlineMs,
							rate_source = :rateSource,
							rate_verified_on = :rateVerifiedOn,
							cache_hit_input_usd_per_token = :cacheHitRate,
							cache_miss_input_usd_per_token = :cacheMissRate,
							input_usd_per_token = :cacheMissRate,
							output_usd_per_token = :outputRate,
							state_reason = null,
							updated_at = :now
						where id = :id
						""")
					.param("validFrom", Timestamp.from(spec.validFrom()))
					.param("expiresAt", Timestamp.from(spec.expiresAt()))
					.param("maxCalls", spec.maxCalls())
					.param("maxInputTokens", spec.maxInputTokens())
					.param("maxOutputTokens", spec.maxOutputTokens())
					.param("maxCostUsd", spec.maxCostUsd())
					.param("deadlineMs", spec.deadlineMs())
					.param("rateSource", ProductLiveContract.RATE_SOURCE)
					.param("rateVerifiedOn", ProductLiveContract.RATE_VERIFIED_ON)
					.param("cacheHitRate", ProductLiveContract.PEAK_CACHE_HIT_INPUT_USD_PER_TOKEN)
					.param("cacheMissRate", ProductLiveContract.PEAK_CACHE_MISS_INPUT_USD_PER_TOKEN)
					.param("outputRate", ProductLiveContract.PEAK_OUTPUT_USD_PER_TOKEN)
					.param("now", Timestamp.from(now))
					.param("id", existing.get().id())
					.update();
				return "renewed " + spec.grantKey() + " without resetting cumulative usage";
			}
			jdbc.sql("""
					insert into live_grant
						(id, grant_key, environment, provider, model, data_policy, state,
							valid_from, expires_at, max_calls, max_input_tokens_per_call,
							max_output_tokens_per_call, max_cost_usd, input_usd_per_token,
							output_usd_per_token, deadline_ms, budget_scope,
							rate_source, rate_verified_on,
							cache_hit_input_usd_per_token, cache_miss_input_usd_per_token,
							created_at, updated_at)
					values (:id, :grantKey, 'PRODUCT', :provider, :model, :dataPolicy, 'ACTIVE',
						:validFrom, :expiresAt, :maxCalls, :maxInputTokens, :maxOutputTokens,
						:maxCostUsd, :cacheMissRate, :outputRate, :deadlineMs, :budgetScope,
						:rateSource, :rateVerifiedOn, :cacheHitRate, :cacheMissRate,
						:now, :now)
					""")
				.param("id", UUID.randomUUID())
				.param("grantKey", spec.grantKey())
				.param("provider", ProductLiveContract.PROVIDER_HOST)
				.param("model", ProductLiveContract.MODEL)
				.param("dataPolicy", ProductLiveContract.DATA_POLICY)
				.param("validFrom", Timestamp.from(spec.validFrom()))
				.param("expiresAt", Timestamp.from(spec.expiresAt()))
				.param("maxCalls", spec.maxCalls())
				.param("maxInputTokens", spec.maxInputTokens())
				.param("maxOutputTokens", spec.maxOutputTokens())
				.param("maxCostUsd", spec.maxCostUsd())
				.param("deadlineMs", spec.deadlineMs())
				.param("budgetScope", spec.budgetScope())
				.param("rateSource", ProductLiveContract.RATE_SOURCE)
				.param("rateVerifiedOn", ProductLiveContract.RATE_VERIFIED_ON)
				.param("cacheHitRate", ProductLiveContract.PEAK_CACHE_HIT_INPUT_USD_PER_TOKEN)
				.param("cacheMissRate", ProductLiveContract.PEAK_CACHE_MISS_INPUT_USD_PER_TOKEN)
				.param("outputRate", ProductLiveContract.PEAK_OUTPUT_USD_PER_TOKEN)
				.param("now", Timestamp.from(now))
				.update();
			return "created " + spec.grantKey() + " with budget scope " + spec.budgetScope();
		});
	}

	public String changeState(String grantKey, String state, String reason) {
		if (!"ACTIVE".equals(state) && !"REVOKED".equals(state) && !"FROZEN".equals(state)) {
			throw new IllegalArgumentException("Grant state must be ACTIVE, REVOKED or FROZEN");
		}
		if (reason == null || reason.isBlank() || reason.length() > 200) {
			throw new IllegalArgumentException("A bounded maintenance reason is required");
		}
		int updated = jdbc.sql("""
				update live_grant
				set state = :state, state_reason = :reason, updated_at = :now
				where grant_key = :grantKey and environment = 'PRODUCT'
				""")
			.param("state", state)
			.param("reason", reason.strip())
			.param("now", Timestamp.from(clock.instant()))
			.param("grantKey", grantKey)
			.update();
		if (updated != 1) {
			throw new IllegalStateException("Product grant does not exist");
		}
		return "changed " + grantKey + " to " + state;
	}

	public String status(String grantKey) {
		GrantStatusRow grant = jdbc.sql("""
				select state, valid_from, expires_at, max_calls, max_cost_usd, budget_scope,
					state_reason
				from live_grant
				where grant_key = :grantKey and environment = 'PRODUCT'
				""")
			.param("grantKey", grantKey)
			.query((rs, row) -> new GrantStatusRow(rs.getString("state"),
					rs.getTimestamp("valid_from").toInstant(),
					rs.getTimestamp("expires_at").toInstant(), rs.getInt("max_calls"),
					rs.getBigDecimal("max_cost_usd"), rs.getString("budget_scope"),
					rs.getString("state_reason")))
			.optional()
			.orElseThrow(() -> new IllegalStateException("Product grant does not exist"));
		CommittedUsage usage = committedUsage(grant.budgetScope());
		return "state=" + grant.state()
				+ " validFrom=" + grant.validFrom()
				+ " expiresAt=" + grant.expiresAt()
				+ " calls=" + usage.usedCalls() + "/" + grant.maxCalls()
				+ " committedUsd=" + usage.committedCost().toPlainString()
				+ "/" + grant.maxCostUsd().toPlainString()
				+ " unknownReservations=" + usage.unknownReservations()
				+ " budgetScope=" + grant.budgetScope()
				+ (grant.stateReason() == null ? "" : " reason=" + grant.stateReason());
	}

	public String resolveUnknownAttempt(UnknownResolution resolution) {
		return transaction.execute(status -> {
			if (resolution.evidence() == null || resolution.evidence().isBlank()
					|| resolution.evidence().length() > 500) {
				throw new IllegalArgumentException("Bounded reliable evidence is required");
			}
			AttemptResolutionRow attempt = jdbc.sql("""
					select a.id, a.usage_state, a.input_usd_per_token,
						a.cache_hit_input_usd_per_token, a.cache_miss_input_usd_per_token,
						a.output_usd_per_token, g.environment, g.budget_scope, g.id as grant_id
					from model_attempt a
					join live_grant g on g.id = a.grant_id
					where a.id = :attemptId
					for update of a, g
					""")
				.param("attemptId", resolution.attemptId())
				.query((rs, row) -> new AttemptResolutionRow(rs.getObject("id", UUID.class),
						rs.getString("usage_state"),
						rs.getBigDecimal("cache_hit_input_usd_per_token"),
						rs.getBigDecimal("cache_miss_input_usd_per_token"),
						rs.getBigDecimal("output_usd_per_token"),
						rs.getString("environment"), rs.getString("budget_scope"),
						rs.getObject("grant_id", UUID.class)))
				.optional()
				.orElseThrow(() -> new IllegalStateException("Try-free Attempt does not exist"));
			if (!"UNKNOWN".equals(attempt.usageState())
					|| !ProductLiveContract.ENVIRONMENT.equals(attempt.environment())) {
				throw new IllegalStateException("Attempt is not an unresolved product Live reservation");
			}
			if (resolution.releasedWithoutCharge()) {
				jdbc.sql("""
						update model_attempt
						set usage_state = 'KNOWN', cost_state = 'KNOWN',
							input_tokens = 0, output_tokens = 0, cached_input_tokens = 0,
							actual_cost_usd = 0, resolution_state = 'RELEASED_BY_EVIDENCE',
							resolution_note = :evidence, resolved_at = :now,
							settled_at = coalesce(settled_at, :now), updated_at = :now
						where id = :attemptId
						""")
					.param("evidence", resolution.evidence().strip())
					.param("now", Timestamp.from(clock.instant()))
					.param("attemptId", attempt.id())
					.update();
				return "released unknown reservation for " + attempt.id()
						+ " using explicit maintenance evidence";
			}
			if (resolution.inputTokens() == null || resolution.outputTokens() == null
					|| resolution.inputTokens() < 0 || resolution.outputTokens() < 0
					|| resolution.cachedInputTokens() < 0
					|| resolution.cachedInputTokens() > resolution.inputTokens()) {
				throw new IllegalArgumentException("Known resolution usage is invalid");
			}
			BigDecimal cost = cachedCost(attempt.cacheHitInputUsdPerToken(),
					attempt.cacheMissInputUsdPerToken(), resolution.inputTokens(),
					resolution.cachedInputTokens(), attempt.outputUsdPerToken(),
					resolution.outputTokens());
			jdbc.sql("""
					update model_attempt
					set usage_state = 'KNOWN', cost_state = 'KNOWN',
						input_tokens = :inputTokens, output_tokens = :outputTokens,
						cached_input_tokens = :cachedInputTokens, actual_cost_usd = :actualCost,
						resolution_state = 'KNOWN_USAGE', resolution_note = :evidence,
						resolved_at = :now, settled_at = coalesce(settled_at, :now),
						updated_at = :now
					where id = :attemptId
					""")
				.param("inputTokens", resolution.inputTokens())
				.param("outputTokens", resolution.outputTokens())
				.param("cachedInputTokens", resolution.cachedInputTokens())
				.param("actualCost", cost)
				.param("evidence", resolution.evidence().strip())
				.param("now", Timestamp.from(clock.instant()))
				.param("attemptId", attempt.id())
				.update();
			return "settled unknown reservation for " + attempt.id()
					+ " with evidenced provider usage";
		});
	}

	private void validate(GrantSpec spec) {
		if (spec.grantKey() == null || spec.grantKey().isBlank()
				|| spec.grantKey().length() > 80
				|| spec.budgetScope() == null || spec.budgetScope().isBlank()
				|| spec.budgetScope().length() > 80
				|| spec.validFrom() == null || spec.expiresAt() == null
				|| !spec.expiresAt().isAfter(spec.validFrom())
				|| spec.maxCalls() < 1
				|| spec.maxInputTokens() < 1 || spec.maxInputTokens() > 32768
				|| spec.maxOutputTokens() < 1 || spec.maxOutputTokens() > 4096
				|| spec.deadlineMs() < 1 || spec.deadlineMs() > 120000
				|| spec.maxCostUsd() == null || spec.maxCostUsd().signum() <= 0) {
			throw new IllegalArgumentException("Product grant values are invalid");
		}
		if (spec.maxInputTokens() != chatProperties.maxInputTokens()
				|| spec.maxOutputTokens() != chatProperties.maxOutputTokens()) {
			throw new IllegalArgumentException(
					"Product grant per-call limits must match the runtime resource contract");
		}
	}

	private Optional<ExistingGrant> lockGrant(String grantKey) {
		return jdbc.sql("""
				select id, environment, budget_scope, state
				from live_grant
				where grant_key = :grantKey
				for update
				""")
			.param("grantKey", grantKey)
			.query((rs, row) -> new ExistingGrant(rs.getObject("id", UUID.class),
					rs.getString("environment"), rs.getString("budget_scope"),
					rs.getString("state")))
			.optional();
	}

	private CommittedUsage committedUsage(String budgetScope) {
		return jdbc.sql("""
				select count(*) as used_calls,
					coalesce(sum(case when a.cost_state = 'KNOWN' then a.actual_cost_usd
						else a.reserved_cost_usd end), 0) as committed_cost,
					count(*) filter (where a.usage_state = 'UNKNOWN') as unknown_reservations
				from model_attempt a
				join live_grant g on g.id = a.grant_id
				where g.environment = 'PRODUCT' and g.budget_scope = :budgetScope
				""")
			.param("budgetScope", budgetScope)
			.query((rs, row) -> new CommittedUsage(rs.getLong("used_calls"),
					rs.getBigDecimal("committed_cost"),
					rs.getLong("unknown_reservations")))
			.single();
	}

	private BigDecimal cachedCost(BigDecimal cacheHitRate, BigDecimal cacheMissRate,
			int inputTokens, int cachedInputTokens, BigDecimal outputRate, int outputTokens) {
		return cacheHitRate.multiply(BigDecimal.valueOf(cachedInputTokens), MathContext.DECIMAL128)
			.add(cacheMissRate.multiply(BigDecimal.valueOf(inputTokens - cachedInputTokens),
					MathContext.DECIMAL128), MathContext.DECIMAL128)
			.add(outputRate.multiply(BigDecimal.valueOf(outputTokens), MathContext.DECIMAL128),
					MathContext.DECIMAL128)
			.setScale(12, RoundingMode.CEILING);
	}

	public record GrantSpec(String grantKey, String budgetScope, Instant validFrom, Instant expiresAt,
			int maxCalls, int maxInputTokens, int maxOutputTokens, long deadlineMs,
			BigDecimal maxCostUsd) {
	}

	public record UnknownResolution(UUID attemptId, boolean releasedWithoutCharge,
			Integer inputTokens, Integer outputTokens, int cachedInputTokens, String evidence) {

		public static UnknownResolution released(UUID attemptId, String evidence) {
			return new UnknownResolution(attemptId, true, 0, 0, 0, evidence);
		}

		public static UnknownResolution known(UUID attemptId, Integer inputTokens,
				Integer outputTokens, int cachedInputTokens, String evidence) {
			return new UnknownResolution(attemptId, false, inputTokens, outputTokens,
					cachedInputTokens, evidence);
		}
	}

	private record ExistingGrant(UUID id, String environment, String budgetScope, String state) {
	}

	private record CommittedUsage(long usedCalls, BigDecimal committedCost,
			long unknownReservations) {
	}

	private record GrantStatusRow(String state, Instant validFrom, Instant expiresAt,
			int maxCalls, BigDecimal maxCostUsd, String budgetScope, String stateReason) {
	}

	private record AttemptResolutionRow(UUID id, String usageState,
			BigDecimal cacheHitInputUsdPerToken, BigDecimal cacheMissInputUsdPerToken,
			BigDecimal outputUsdPerToken, String environment, String budgetScope, UUID grantId) {
	}
}
