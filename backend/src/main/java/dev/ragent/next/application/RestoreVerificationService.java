package dev.ragent.next.application;

import java.util.List;
import java.util.Set;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class RestoreVerificationService {

	private static final Set<String> LIVE_GRANT_COLUMNS = Set.of(
			"id", "grant_key", "environment", "provider", "model", "data_policy", "state",
			"valid_from", "expires_at", "max_calls", "max_input_tokens_per_call",
			"max_output_tokens_per_call", "max_cost_usd", "input_usd_per_token",
			"output_usd_per_token", "deadline_ms", "budget_scope", "rate_source",
			"rate_verified_on", "cache_hit_input_usd_per_token",
			"cache_miss_input_usd_per_token", "state_reason", "revoked_at");

	private static final Set<String> PRODUCT_GUARD_COLUMNS = Set.of(
			"id", "state", "state_reason", "review_note", "reviewed_at", "updated_at");

	private final DataSource dataSource;
	private final JdbcClient jdbc;

	public RestoreVerificationService(DataSource dataSource, JdbcClient jdbc) {
		this.dataSource = dataSource;
		this.jdbc = jdbc;
	}

	public String verifyV5() {
		try {
			Flyway.configure()
				.dataSource(dataSource)
				.locations("classpath:db/migration")
				.load()
				.validate();
		}
		catch (FlywayException exception) {
			throw new IllegalStateException(
					"Restored database failed Flyway validation or checksum verification",
					exception);
		}

		String version = jdbc.sql("""
				select version
				from flyway_schema_history
				where success
				order by installed_rank desc
				limit 1
				""")
			.query(String.class)
			.optional()
			.orElseThrow(() -> new IllegalStateException(
					"Restored database has no successful Flyway migration history"));
		if (!"5".equals(version)) {
			throw new IllegalStateException(
					"Restored database Flyway version must be 5, but was " + version);
		}
		long failed = jdbc.sql("""
				select count(*) from flyway_schema_history where success = false
				""")
			.query(Long.class)
			.single();
		if (failed != 0) {
			throw new IllegalStateException("Restored database contains failed migrations");
		}
		requireTable("product_budget_guard");
		requireTable("live_grant");
		requireColumns("live_grant", LIVE_GRANT_COLUMNS);
		requireColumns("product_budget_guard", PRODUCT_GUARD_COLUMNS);
		requireObject("""
				select count(*)
				from pg_trigger t
				join pg_class c on c.oid = t.tgrelid
				join pg_namespace n on n.oid = c.relnamespace
				where n.nspname = 'public'
					and c.relname = 'live_grant'
					and t.tgname = 'live_grant_revocation_guard'
					and not t.tgisinternal
				""", "V5 revoked-grant trigger");
		requireObject("""
				select count(*)
				from pg_constraint
				where conname = 'live_grant_revocation_fact'
					and conrelid = 'public.live_grant'::regclass
				""", "V5 revoked-grant constraint");

		String guardState = jdbc.sql("""
				select state from product_budget_guard where id = 1
				""")
			.query(String.class)
			.optional()
			.orElseThrow(() -> new IllegalStateException(
					"Restored database product budget guard is missing"));
		if (!"FROZEN".equals(guardState)) {
			throw new IllegalStateException(
					"Restored database product budget guard is not FROZEN");
		}
		long activeGrants = jdbc.sql("""
				select count(*)
				from live_grant
				where environment = 'PRODUCT' and state = 'ACTIVE'
				""")
			.query(Long.class)
			.single();
		if (activeGrants != 0) {
			throw new IllegalStateException(
					"Restored database still contains an ACTIVE PRODUCT grant");
		}
		return "restoreValidation=PASS flywayVersion=5 checksum=PASS "
				+ "productGuard=FROZEN activeProductGrants=0 "
				+ "revokedAt=PRESENT revocationTrigger=PRESENT revocationConstraint=PRESENT";
	}

	private void requireTable(String table) {
		Boolean exists = jdbc.sql("select to_regclass(:table) is not null")
			.param("table", "public." + table)
			.query(Boolean.class)
			.single();
		if (!Boolean.TRUE.equals(exists)) {
			throw new IllegalStateException("Restored database table is missing: " + table);
		}
	}

	private void requireColumns(String table, Set<String> required) {
		List<String> actual = jdbc.sql("""
				select column_name
				from information_schema.columns
				where table_schema = 'public' and table_name = :table
				""")
			.param("table", table)
			.query(String.class)
			.list();
		if (!actual.containsAll(required)) {
			throw new IllegalStateException(
					"Restored database table has an incomplete structure: " + table);
		}
	}

	private void requireObject(String sql, String description) {
		Long count = jdbc.sql(sql).query(Long.class).single();
		if (count == null || count == 0) {
			throw new IllegalStateException(
					"Restored database is missing " + description);
		}
	}
}
