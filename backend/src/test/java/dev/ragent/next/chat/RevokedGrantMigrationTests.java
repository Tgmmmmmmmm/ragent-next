package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class RevokedGrantMigrationTests {

	@AfterAll
	static void dropIsolatedDatabases() {
		PostgresTestSupport.dropCreatedDatabases(RevokedGrantMigrationTests.class);
	}

	@Test
	void v5BackfillsAndProtectsExistingRevokedGrants() {
		String databaseUrl = PostgresTestSupport.createIsolatedDatabase("ragent_v5_revocation");
		DriverManagerDataSource dataSource = new DriverManagerDataSource(databaseUrl,
				PostgresTestSupport.username(), PostgresTestSupport.password());
		Flyway.configure()
			.dataSource(dataSource)
			.locations("classpath:db/migration")
			.target(MigrationVersion.fromVersion("4"))
			.load()
			.migrate();
		JdbcClient jdbc = JdbcClient.create(dataSource);
		Instant revokedAt = Instant.parse("2026-01-02T03:04:05Z");
		jdbc.sql("""
				insert into live_grant
					(id, grant_key, environment, provider, model, data_policy, state,
						valid_from, expires_at, max_calls, max_input_tokens_per_call,
						max_output_tokens_per_call, max_cost_usd, input_usd_per_token,
						output_usd_per_token, deadline_ms, budget_scope, rate_source,
						rate_verified_on, cache_hit_input_usd_per_token,
						cache_miss_input_usd_per_token, created_at, updated_at)
				values (:id, 'legacy-revoked', 'PRODUCT', 'api.deepseek.com', 'deepseek-flash',
					'PRODUCT_NON_SENSITIVE', 'REVOKED', :validFrom, :expiresAt, 2, 32768,
					4096, 1.00, 0.0000003, 0.0000012, 120000, 'product-global',
					'https://api-docs.deepseek.com/quick_start/pricing/', CURRENT_DATE,
					0.000000006, 0.0000003, :revokedAt, :revokedAt)
				""")
			.param("id", UUID.randomUUID())
			.param("validFrom", Timestamp.from(revokedAt.minusSeconds(60)))
			.param("expiresAt", Timestamp.from(revokedAt.plusSeconds(3600)))
			.param("revokedAt", Timestamp.from(revokedAt))
			.update();

		Flyway.configure()
			.dataSource(dataSource)
			.locations("classpath:db/migration")
			.load()
			.migrate();

		assertThat(jdbc.sql("""
				select version from flyway_schema_history
				where success order by installed_rank desc limit 1
				""").query(String.class).single()).isEqualTo("5");
		assertThat(jdbc.sql("""
				select revoked_at from live_grant where grant_key = 'legacy-revoked'
				""").query(Timestamp.class).single().toInstant()).isEqualTo(revokedAt);
		assertThatThrownBy(() -> jdbc.sql("""
				update live_grant set state = 'FROZEN'
				where grant_key = 'legacy-revoked'
				""").update()).isInstanceOf(DataAccessException.class);
		assertThat(jdbc.sql("""
				select state, revoked_at is not null
				from live_grant where grant_key = 'legacy-revoked'
				""").query((rs, row) -> new RevocationState(rs.getString("state"),
				rs.getBoolean(2))).single()).isEqualTo(new RevocationState("REVOKED", true));
	}

	private record RevocationState(String state, boolean hasRevokedAt) {
	}
}
