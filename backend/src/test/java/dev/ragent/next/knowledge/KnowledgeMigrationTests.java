package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import dev.ragent.next.chat.PostgresTestSupport;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class KnowledgeMigrationTests {

	@AfterAll
	static void dropIsolatedDatabases() {
		PostgresTestSupport.dropCreatedDatabases(KnowledgeMigrationTests.class);
	}

	@Test
	void migratesV1ThroughV6ForwardToV7WithPgvectorAndChunks() {
		String url = PostgresTestSupport.createIsolatedDatabase("knowledge_migration");
		DriverManagerDataSource dataSource = new DriverManagerDataSource(url,
				PostgresTestSupport.username(), PostgresTestSupport.password());
		Flyway.configure()
			.dataSource(dataSource)
			.locations("classpath:db/migration")
			.target(MigrationVersion.fromVersion("5"))
			.load()
			.migrate();
		JdbcClient jdbc = JdbcClient.create(dataSource);
		assertThat(latestVersion(jdbc)).isEqualTo("5");
		assertThat(jdbc.sql("select to_regclass('public.knowledge_base') is null")
			.query(Boolean.class)
			.single()).isTrue();
		assertThat(jdbc.sql("select count(*) from pg_extension where extname = 'vector'")
			.query(Long.class)
			.single()).isZero();

		Flyway.configure()
			.dataSource(dataSource)
			.locations("classpath:db/migration")
			.load()
			.migrate();
		assertThat(latestVersion(jdbc)).isEqualTo("7");
		assertThat(jdbc.sql("select to_regclass('public.knowledge_chunk') is not null")
			.query(Boolean.class)
			.single()).isTrue();
		assertThat(jdbc.sql("select to_regclass('public.knowledge_base') is not null")
			.query(Boolean.class)
			.single()).isTrue();
		assertThat(jdbc.sql("select extversion from pg_extension where extname = 'vector'")
			.query(String.class)
			.single()).isNotBlank();
	}

	private static String latestVersion(JdbcClient jdbc) {
		return jdbc.sql("""
				select version from flyway_schema_history
				where success order by installed_rank desc limit 1
				""").query(String.class).single();
	}

}
