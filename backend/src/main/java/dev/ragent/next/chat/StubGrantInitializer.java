package dev.ragent.next.chat;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Creates an idempotent synthetic-only grant for the isolated Stub runtime.
 * Existing consumption is never reset by application startup.
 */
@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
final class StubGrantInitializer implements ApplicationRunner {

	private final ChatModeProperties modeProperties;
	private final StubModelProperties stubProperties;
	private final JdbcClient jdbc;
	private final Clock clock;
	private final SingleInstanceGuard instanceGuard;
	private final ChatProperties chatProperties;

	StubGrantInitializer(ChatModeProperties modeProperties, StubModelProperties stubProperties,
			JdbcClient jdbc, Clock clock, SingleInstanceGuard instanceGuard,
			ChatProperties chatProperties) {
		this.modeProperties = modeProperties;
		this.stubProperties = stubProperties;
		this.jdbc = jdbc;
		this.clock = clock;
		this.instanceGuard = instanceGuard;
		this.chatProperties = chatProperties;
	}

	@Override
	public void run(ApplicationArguments arguments) {
		if (modeProperties.mode() != ChatMode.STUB) {
			return;
		}
		instanceGuard.requireReady();
		validate();
		Timestamp now = Timestamp.from(clock.instant());
		jdbc.sql("""
				insert into live_grant
					(id, grant_key, environment, provider, model, data_policy, state,
						valid_from, expires_at, max_calls, max_input_tokens_per_call,
						max_output_tokens_per_call, max_cost_usd, input_usd_per_token,
						output_usd_per_token, deadline_ms, budget_scope,
						cache_hit_input_usd_per_token, cache_miss_input_usd_per_token,
						rag_allowed, created_at, updated_at)
				values (:id, :grantKey, 'STUB_SYNTHETIC', :provider, :model, 'SYNTHETIC_ONLY',
					'ACTIVE', :now, :expiresAt, :maxCalls, :maxInputTokens, :maxOutputTokens,
					:maxCost, :inputRate, :outputRate, :deadlineMs, :grantKey,
					:inputRate, :inputRate, true, :now, :now)
				on conflict (grant_key) do update
				set provider = excluded.provider,
					model = excluded.model,
					max_input_tokens_per_call = excluded.max_input_tokens_per_call,
					max_output_tokens_per_call = excluded.max_output_tokens_per_call,
					deadline_ms = excluded.deadline_ms,
					cache_hit_input_usd_per_token = excluded.cache_hit_input_usd_per_token,
					cache_miss_input_usd_per_token = excluded.cache_miss_input_usd_per_token,
					input_usd_per_token = excluded.input_usd_per_token,
					output_usd_per_token = excluded.output_usd_per_token,
					rag_allowed = true,
					updated_at = excluded.updated_at
				where live_grant.state <> 'REVOKED'
				""")
			.param("id", UUID.randomUUID())
			.param("grantKey", stubProperties.grantKey())
			.param("provider", stubProperties.allowedHost())
			.param("model", stubProperties.model())
			.param("now", now)
			.param("expiresAt", Timestamp.from(clock.instant().plus(Duration.ofHours(24))))
			.param("maxCalls", stubProperties.maxCalls())
			.param("maxInputTokens", stubProperties.maxInputTokens())
			.param("maxOutputTokens", stubProperties.maxOutputTokens())
			.param("maxCost", stubProperties.maxCostUsd())
			.param("inputRate", stubProperties.inputUsdPerToken())
			.param("outputRate", stubProperties.outputUsdPerToken())
			.param("deadlineMs", chatProperties.deadline().toMillis())
			.update();
	}

	private void validate() {
		if (stubProperties.maxCalls() < 1
				|| stubProperties.maxInputTokens() < 1
				|| stubProperties.maxOutputTokens() < 1
				|| stubProperties.maxCostUsd() == null
				|| stubProperties.maxCostUsd().signum() <= 0
				|| stubProperties.inputUsdPerToken() == null
				|| stubProperties.inputUsdPerToken().signum() < 0
				|| stubProperties.outputUsdPerToken() == null
				|| stubProperties.outputUsdPerToken().signum() < 0
				|| stubProperties.maxCostUsd().compareTo(BigDecimal.ZERO) <= 0) {
			throw new IllegalStateException("Stub synthetic grant configuration is invalid");
		}
	}
}
