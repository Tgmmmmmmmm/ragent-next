package dev.ragent.next.chat;

import java.math.BigDecimal;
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
			ProductBudgetGuard guard = lockProductBudgetGuard();
			if (!"NORMAL".equals(guard.state())) {
				throw new IllegalStateException(
						"Global PRODUCT budget is frozen; resolve the outstanding review first");
			}
			Optional<ExistingGrant> existing = lockGrant(spec.grantKey());
			if (existing.isPresent()) {
				if (!ProductLiveContract.ENVIRONMENT.equals(existing.get().environment())
						|| !spec.budgetScope().equals(existing.get().budgetScope())) {
					throw new IllegalStateException(
							"Existing grant environment or budget scope differs; refusing to reset its budget");
				}
				if (!"ACTIVE".equals(existing.get().state())) {
					throw new IllegalStateException(
							"Cannot change a revoked or frozen grant through upsert; use explicit maintenance");
				}
				CommittedUsage usage = committedUsage();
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
							rag_allowed = :ragAllowed,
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
					.param("ragAllowed", spec.ragAllowed())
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
							rag_allowed, created_at, updated_at)
					values (:id, :grantKey, 'PRODUCT', :provider, :model, :dataPolicy, 'ACTIVE',
						:validFrom, :expiresAt, :maxCalls, :maxInputTokens, :maxOutputTokens,
						:maxCostUsd, :cacheMissRate, :outputRate, :deadlineMs, :budgetScope,
						:rateSource, :rateVerifiedOn, :cacheHitRate, :cacheMissRate,
						:ragAllowed, :now, :now)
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
				.param("ragAllowed", spec.ragAllowed())
				.param("now", Timestamp.from(now))
				.update();
			return "created " + spec.grantKey() + " with the single global PRODUCT budget scope";
		});
	}

	public String changeState(String grantKey, String state, String reason) {
		if (!"REVOKED".equals(state) && !"FROZEN".equals(state)) {
			throw new IllegalArgumentException(
					"Grant state must be REVOKED or FROZEN; use resume-product-grant for activation");
		}
		if (reason == null || reason.isBlank() || reason.length() > 200) {
			throw new IllegalArgumentException("A bounded maintenance reason is required");
		}
		return transaction.execute(status -> {
			lockProductBudgetGuard();
			ExistingGrant grant = lockGrant(grantKey)
				.orElseThrow(() -> new IllegalStateException("Product grant does not exist"));
			if (!ProductLiveContract.ENVIRONMENT.equals(grant.environment())) {
				throw new IllegalStateException("Grant is not a PRODUCT grant");
			}
			if ("REVOKED".equals(grant.state())) {
				throw new IllegalStateException(
						"A revoked grant is terminal and cannot be changed");
			}
			jdbc.sql("""
					update live_grant
					set state = :state,
						state_reason = :reason,
						revoked_at = case when :state = 'REVOKED'
							then coalesce(revoked_at, :now) else revoked_at end,
						updated_at = :now
					where id = :id
					""")
				.param("state", state)
				.param("reason", reason.strip())
				.param("now", Timestamp.from(clock.instant()))
				.param("id", grant.id())
				.update();
			return "changed " + grantKey + " to " + state;
		});
	}

	public String resume(String grantKey, String evidence) {
		requireEvidence(evidence);
		return transaction.execute(status -> {
			ProductBudgetGuard guard = lockProductBudgetGuard();
			ExistingGrant grant = lockGrant(grantKey)
				.orElseThrow(() -> new IllegalStateException("Product grant does not exist"));
			if (!ProductLiveContract.ENVIRONMENT.equals(grant.environment())) {
				throw new IllegalStateException("Grant is not a PRODUCT grant");
			}
			if ("REVOKED".equals(grant.state())) {
				throw new IllegalStateException(
						"A revoked grant cannot be reactivated; create a new authorization");
			}
			if (!"NORMAL".equals(guard.state()) || unresolvedAnomalies() != 0) {
				throw new IllegalStateException(
						"Global PRODUCT anomalies must be resolved before an explicit resume");
			}
			if ("ACTIVE".equals(grant.state())) {
				return "grant " + grantKey + " is already ACTIVE";
			}
			jdbc.sql("""
					update live_grant
					set state = 'ACTIVE', state_reason = null, updated_at = :now
					where id = :id and state = 'FROZEN'
					""")
				.param("now", Timestamp.from(clock.instant()))
				.param("id", grant.id())
				.update();
			return "resumed " + grantKey + " after explicit safety check: " + evidence.strip();
		});
	}

	public String appendBudget(String grantKey, int additionalCalls, BigDecimal additionalCostUsd,
			String evidence) {
		if (additionalCalls < 1) {
			throw new IllegalArgumentException("additional-calls must be positive");
		}
		if (additionalCostUsd == null || additionalCostUsd.signum() <= 0) {
			throw new IllegalArgumentException("additional-cost-usd must be positive");
		}
		requireEvidence(evidence);
		return transaction.execute(status -> {
			ProductBudgetGuard guard = lockProductBudgetGuard();
			ExistingGrant grant = lockGrant(grantKey)
				.orElseThrow(() -> new IllegalStateException("Product grant does not exist"));
			if (!ProductLiveContract.ENVIRONMENT.equals(grant.environment())
					|| !"ACTIVE".equals(grant.state())
					|| !"NORMAL".equals(guard.state())) {
				throw new IllegalStateException(
						"Only an ACTIVE product grant in a NORMAL budget domain can be extended");
			}
			jdbc.sql("""
					update live_grant
					set max_calls = max_calls + :additionalCalls,
						max_cost_usd = max_cost_usd + :additionalCost,
						updated_at = :now
					where id = :id
					""")
				.param("additionalCalls", additionalCalls)
				.param("additionalCost", additionalCostUsd)
				.param("now", Timestamp.from(clock.instant()))
				.param("id", grant.id())
				.update();
			return "explicitly appended " + additionalCalls + " calls and "
					+ additionalCostUsd.toPlainString() + " USD to " + grantKey
					+ " without resetting cumulative usage: " + evidence.strip();
		});
	}

	public String status(String grantKey) {
		GrantStatusRow grant = jdbc.sql("""
				select state, valid_from, expires_at, max_calls, max_cost_usd, budget_scope,
					state_reason, rag_allowed
				from live_grant
				where grant_key = :grantKey and environment = 'PRODUCT'
				""")
			.param("grantKey", grantKey)
			.query((rs, row) -> new GrantStatusRow(rs.getString("state"),
					rs.getTimestamp("valid_from").toInstant(),
					rs.getTimestamp("expires_at").toInstant(), rs.getInt("max_calls"),
					rs.getBigDecimal("max_cost_usd"), rs.getString("budget_scope"),
					rs.getString("state_reason"), rs.getBoolean("rag_allowed")))
			.optional()
			.orElseThrow(() -> new IllegalStateException("Product grant does not exist"));
		ProductBudgetGuard guard = productBudgetGuard();
		CommittedUsage usage = committedUsage();
		return "state=" + grant.state()
				+ " validFrom=" + grant.validFrom()
				+ " expiresAt=" + grant.expiresAt()
				+ " calls=" + usage.usedCalls() + "/" + grant.maxCalls()
				+ " committedUsd=" + usage.committedCost().toPlainString()
				+ "/" + grant.maxCostUsd().toPlainString()
				+ " unknownReservations=" + usage.unknownReservations()
				+ " budgetScope=" + grant.budgetScope()
				+ " ragAllowed=" + grant.ragAllowed()
				+ " budgetDomain=" + guard.state()
				+ " unresolvedAnomalies=" + unresolvedAnomalies()
				+ (grant.stateReason() == null ? "" : " reason=" + grant.stateReason());
	}

	public String resolveUnknownAttempt(UnknownResolution resolution) {
		return transaction.execute(status -> {
			if (resolution.evidence() == null || resolution.evidence().isBlank()
					|| resolution.evidence().length() > 500) {
				throw new IllegalArgumentException("Bounded reliable evidence is required");
			}
			String manualEvidence = "Manual evidence (not a supplier bill): "
					+ resolution.evidence().strip();
			if (manualEvidence.length() > 500) {
				throw new IllegalArgumentException(
						"Known-resolution evidence is too long after safety labeling");
			}
			AttemptResolutionRow attempt = loadAttemptResolution(resolution.attemptId());
			if (!"NONE".equals(attempt.resolutionState())) {
				return "Attempt " + attempt.id() + " is already resolved";
			}
			if (!"UNKNOWN".equals(attempt.usageState())) {
				throw new IllegalStateException("Attempt is not an unresolved reservation");
			}
			if (!ProductLiveContract.ENVIRONMENT.equals(attempt.environment())) {
				throw new IllegalStateException("Attempt is not an unresolved product Live reservation");
			}
			lockProductBudgetGuard();
			lockGrantById(attempt.grantId());
			attempt = lockAttemptResolution(attempt.id());
			if (!"NONE".equals(attempt.resolutionState())) {
				return "Attempt " + attempt.id() + " is already resolved";
			}
			if (!"UNKNOWN".equals(attempt.usageState())) {
				throw new IllegalStateException("Attempt reservation changed during resolution");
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
					|| resolution.cachedInputTokens() < 0) {
				throw new IllegalArgumentException("Known resolution usage is incomplete");
			}
			AttemptUsagePolicy.AppliedUsage applied;
			try {
				applied = AttemptUsagePolicy.apply(resolution.inputTokens(),
						resolution.outputTokens(), resolution.cachedInputTokens(),
						attempt.reservedInputTokens(), attempt.reservedOutputTokens(),
						attempt.reservedCostUsd(), attempt.cacheHitInputUsdPerToken(),
						attempt.cacheMissInputUsdPerToken(), attempt.outputUsdPerToken());
			}
			catch (IllegalArgumentException exception) {
				throw new IllegalArgumentException(
						"Known resolution usage is inconsistent with the reservation", exception);
			}
			jdbc.sql("""
					update model_attempt
					set usage_state = 'KNOWN', cost_state = 'KNOWN',
						input_tokens = :inputTokens, output_tokens = :outputTokens,
						cached_input_tokens = :cachedInputTokens, actual_cost_usd = :actualCost,
						provider_failure_code = coalesce(provider_failure_code, :failureCode),
						anomaly_state = case when :withinReservation
							then anomaly_state else 'UNRESOLVED' end,
						resolution_state = 'KNOWN_USAGE', resolution_note = :evidence,
						resolved_at = :now, settled_at = coalesce(settled_at, :now),
						updated_at = :now
					where id = :attemptId
					""")
				.param("inputTokens", applied.inputTokens())
				.param("outputTokens", applied.outputTokens())
				.param("cachedInputTokens", applied.cachedInputTokens())
				.param("actualCost", applied.actualCost())
				.param("failureCode", applied.withinReservation()
						? null : "usage_over_reservation")
				.param("withinReservation", applied.withinReservation())
				.param("evidence", manualEvidence)
				.param("now", Timestamp.from(clock.instant()))
				.param("attemptId", attempt.id())
				.update();
			if (!applied.withinReservation()) {
				freezeProductBudget(attempt.grantId(), clock.instant());
				return "settled unknown reservation for " + attempt.id()
						+ " with evidenced usage outside the reservation; global PRODUCT frozen";
			}
			return "settled unknown reservation for " + attempt.id()
					+ " with manual evidenced usage";
		});
	}

	public String resolveProductAnomaly(UUID attemptId, String evidence) {
		requireEvidence(evidence);
		return transaction.execute(status -> {
			AttemptResolutionRow attempt = loadAttemptResolution(attemptId);
			if (!ProductLiveContract.ENVIRONMENT.equals(attempt.environment())) {
				throw new IllegalStateException("Attempt is not a PRODUCT attempt");
			}
			lockProductBudgetGuard();
			lockGrantById(attempt.grantId());
			attempt = lockAttemptResolution(attempt.id());
			if ("RESOLVED".equals(attempt.anomalyState())) {
				return "PRODUCT anomaly for " + attempt.id() + " is already resolved";
			}
			if (!"UNRESOLVED".equals(attempt.anomalyState())) {
				throw new IllegalStateException("Attempt has no unresolved PRODUCT anomaly");
			}
			Instant now = clock.instant();
			jdbc.sql("""
					update model_attempt
					set anomaly_state = 'RESOLVED',
						anomaly_note = :evidence,
						anomaly_resolved_at = :now,
						updated_at = :now
					where id = :id
					""")
				.param("evidence", evidence.strip())
				.param("now", Timestamp.from(now))
				.param("id", attempt.id())
				.update();
			if (unresolvedAnomalies() == 0) {
				normalizeProductBudgetGuard(evidence, now);
			}
			return "resolved PRODUCT anomaly for " + attempt.id()
					+ "; grant activation still requires an explicit resume";
		});
	}

	public String confirmProductBudgetReview(String evidence) {
		requireEvidence(evidence);
		return transaction.execute(status -> {
			ProductBudgetGuard guard = lockProductBudgetGuard();
			long unresolved = unresolvedAnomalies();
			if (unresolved != 0) {
				throw new IllegalStateException(
						"Unresolved PRODUCT anomalies remain: " + unresolved);
			}
			Instant now = clock.instant();
			if (!"NORMAL".equals(guard.state())) {
				normalizeProductBudgetGuard(evidence, now);
			}
			return "confirmed global PRODUCT budget and fee review; "
					+ "grant activation still requires an explicit resume";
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
		if (!ProductLiveContract.PRODUCT_BUDGET_SCOPE.equals(spec.budgetScope())) {
			throw new IllegalArgumentException(
					"PRODUCT grants must use the single global budget scope");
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

	private void lockGrantById(UUID grantId) {
		jdbc.sql("select id from live_grant where id = :id for update")
			.param("id", grantId)
			.query(UUID.class)
			.single();
	}

	private ProductBudgetGuard lockProductBudgetGuard() {
		return jdbc.sql("""
				select state, state_reason
				from product_budget_guard
				where id = 1
				for update
				""")
			.query((rs, row) -> new ProductBudgetGuard(rs.getString("state"),
					rs.getString("state_reason")))
			.single();
	}

	private ProductBudgetGuard productBudgetGuard() {
		return jdbc.sql("""
				select state, state_reason
				from product_budget_guard
				where id = 1
				""")
			.query((rs, row) -> new ProductBudgetGuard(rs.getString("state"),
					rs.getString("state_reason")))
			.single();
	}

	private AttemptResolutionRow loadAttemptResolution(UUID attemptId) {
		return jdbc.sql(ATTEMPT_RESOLUTION_SQL)
			.param("attemptId", attemptId)
			.query(this::attemptResolutionRow)
			.optional()
			.orElseThrow(() -> new IllegalStateException("Product Live Attempt does not exist"));
	}

	private AttemptResolutionRow lockAttemptResolution(UUID attemptId) {
		return jdbc.sql(ATTEMPT_RESOLUTION_SQL + " for update of a, g")
			.param("attemptId", attemptId)
			.query(this::attemptResolutionRow)
			.single();
	}

	private AttemptResolutionRow attemptResolutionRow(java.sql.ResultSet rs, int row)
			throws java.sql.SQLException {
		return new AttemptResolutionRow(rs.getObject("id", UUID.class),
				rs.getString("usage_state"),
				rs.getLong("reserved_input_tokens"),
				rs.getInt("reserved_output_tokens"),
				rs.getBigDecimal("reserved_cost_usd"),
				rs.getBigDecimal("cache_hit_input_usd_per_token"),
				rs.getBigDecimal("cache_miss_input_usd_per_token"),
				rs.getBigDecimal("output_usd_per_token"),
				rs.getString("environment"), rs.getString("budget_scope"),
				rs.getObject("grant_id", UUID.class),
				rs.getString("resolution_state"), rs.getString("anomaly_state"));
	}

	private CommittedUsage committedUsage() {
		return jdbc.sql("""
				select count(*) as used_calls,
					coalesce(sum(case when a.cost_state = 'KNOWN' then a.actual_cost_usd
						else a.reserved_cost_usd end), 0) as committed_cost,
					count(*) filter (where a.usage_state = 'UNKNOWN') as unknown_reservations
				from model_attempt a
				join live_grant g on g.id = a.grant_id
				where g.environment = 'PRODUCT'
				""")
			.query((rs, row) -> new CommittedUsage(rs.getLong("used_calls"),
					rs.getBigDecimal("committed_cost"),
					rs.getLong("unknown_reservations")))
			.single();
	}

	private long unresolvedAnomalies() {
		return jdbc.sql("""
				select count(*)
				from model_attempt a
				join live_grant g on g.id = a.grant_id
				where g.environment = 'PRODUCT' and a.anomaly_state = 'UNRESOLVED'
				""")
			.query(Long.class)
			.single();
	}

	private void normalizeProductBudgetGuard(String evidence, Instant now) {
		jdbc.sql("""
				update product_budget_guard
				set state = 'NORMAL',
					state_reason = null,
					review_note = :evidence,
					reviewed_at = :now,
					updated_at = :now
				where id = 1
				""")
			.param("evidence", evidence.strip())
			.param("now", Timestamp.from(now))
			.update();
	}

	private void freezeProductBudget(UUID grantId, Instant now) {
		jdbc.sql("""
				update product_budget_guard
				set state = 'FROZEN',
					state_reason = 'Automatic global PRODUCT freeze after a usage anomaly.',
					updated_at = :now
				where id = 1
				""")
			.param("now", Timestamp.from(now))
			.update();
		jdbc.sql("""
				update live_grant
				set state = 'FROZEN',
					state_reason = 'Automatic global PRODUCT freeze after a usage anomaly.',
					updated_at = :now
				where id = :id and state = 'ACTIVE'
				""")
			.param("now", Timestamp.from(now))
			.param("id", grantId)
			.update();
	}

	private void requireEvidence(String evidence) {
		if (evidence == null || evidence.isBlank() || evidence.length() > 500) {
			throw new IllegalArgumentException("Bounded reliable evidence is required");
		}
	}

	private static final String ATTEMPT_RESOLUTION_SQL = """
			select a.id, a.usage_state, a.reserved_input_tokens, a.reserved_output_tokens,
				a.reserved_cost_usd, a.cache_hit_input_usd_per_token,
				a.cache_miss_input_usd_per_token, a.output_usd_per_token,
				a.resolution_state, a.anomaly_state, g.environment, g.budget_scope,
				g.id as grant_id
			from model_attempt a
			join live_grant g on g.id = a.grant_id
			where a.id = :attemptId
			""";

	public record GrantSpec(String grantKey, String budgetScope, Instant validFrom, Instant expiresAt,
			int maxCalls, int maxInputTokens, int maxOutputTokens, long deadlineMs,
			BigDecimal maxCostUsd, boolean ragAllowed) {

		public GrantSpec(String grantKey, String budgetScope, Instant validFrom, Instant expiresAt,
				int maxCalls, int maxInputTokens, int maxOutputTokens, long deadlineMs,
				BigDecimal maxCostUsd) {
			this(grantKey, budgetScope, validFrom, expiresAt, maxCalls, maxInputTokens,
					maxOutputTokens, deadlineMs, maxCostUsd, false);
		}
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
			int maxCalls, BigDecimal maxCostUsd, String budgetScope, String stateReason,
			boolean ragAllowed) {
	}

	private record AttemptResolutionRow(UUID id, String usageState,
			long reservedInputTokens, int reservedOutputTokens, BigDecimal reservedCostUsd,
			BigDecimal cacheHitInputUsdPerToken, BigDecimal cacheMissInputUsdPerToken,
			BigDecimal outputUsdPerToken, String environment, String budgetScope, UUID grantId,
			String resolutionState, String anomalyState) {
	}

	private record ProductBudgetGuard(String state, String stateReason) {
	}
}
