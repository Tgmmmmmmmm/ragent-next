package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.ragent.next.application.RestoreVerificationService;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class RestoreVerificationServiceTests {

	@AfterAll
	static void dropIsolatedDatabases() {
		PostgresTestSupport.dropCreatedDatabases(RestoreVerificationServiceTests.class);
	}

	@Test
	void verifiesCurrentSemanticsAndRollsBackItsBehaviorProbe() {
		Fixture fixture = fixture("normal_semantics");

		String result = fixture.service().verifyCurrent();

		assertThat(result)
			.contains("flywayVersion=6")
			.contains("knowledgeFoundation=PASS")
			.contains("vectorExtension=SEMANTIC_PASS")
			.contains("revocationTrigger=SEMANTIC_PASS")
			.contains("revocationConstraint=SEMANTIC_PASS")
			.contains("revocationProbe=ROLLED_BACK");
		assertThat(fixture.jdbc().sql("select count(*) from live_grant")
			.query(Long.class)
			.single()).isZero();
	}

	@Test
	void rejectsNoopFunctionAndTrueConstraintWithMatchingNames() {
		Fixture fixture = fixture("noop_semantics");
		fixture.jdbc().sql("""
				create or replace function ragent_guard_live_grant_revocation()
				returns trigger language plpgsql as $$
				begin
				    return new;
				end;
				$$
				""").update();
		fixture.jdbc().sql("""
				alter table live_grant drop constraint live_grant_revocation_fact
				""").update();
		fixture.jdbc().sql("""
				alter table live_grant
					add constraint live_grant_revocation_fact check (true)
				""").update();

		assertThatThrownBy(fixture.service()::verifyCurrent)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("trigger function definition is invalid");
	}

	@Test
	void rejectsDisabledTriggerDespiteMatchingNames() {
		Fixture fixture = fixture("disabled_trigger");
		fixture.jdbc().sql("""
				alter table live_grant disable trigger live_grant_revocation_guard
				""").update();

		assertThatThrownBy(fixture.service()::verifyCurrent)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("trigger metadata is invalid");
	}

	private static Fixture fixture(String purpose) {
		String databaseUrl = PostgresTestSupport.createIsolatedDatabase(
				"restore_verification_" + purpose);
		DriverManagerDataSource dataSource = new DriverManagerDataSource(
				databaseUrl, PostgresTestSupport.username(), PostgresTestSupport.password());
		Flyway.configure()
			.dataSource(dataSource)
			.locations("classpath:db/migration")
			.load()
			.migrate();
		JdbcClient jdbc = JdbcClient.create(dataSource);
		jdbc.sql("""
				update product_budget_guard
				set state = 'FROZEN', state_reason = 'Synthetic restore verification'
				where id = 1
				""").update();
		return new Fixture(new RestoreVerificationService(dataSource, jdbc), jdbc);
	}

	private record Fixture(RestoreVerificationService service, JdbcClient jdbc) {
	}
}
