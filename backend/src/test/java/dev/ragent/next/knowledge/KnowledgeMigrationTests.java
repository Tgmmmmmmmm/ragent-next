package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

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
	void migratesV1ThroughV6ForwardToV8WithPgvectorAndRagChat() {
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
			.target(MigrationVersion.fromVersion("6"))
			.load()
			.migrate();
		assertThat(latestVersion(jdbc)).isEqualTo("6");
		UUID accountId = UUID.randomUUID();
		UUID knowledgeBaseId = UUID.randomUUID();
		UUID documentId = UUID.randomUUID();
		UUID versionId = UUID.randomUUID();
		byte[] content = "synthetic V6 knowledge".getBytes(StandardCharsets.UTF_8);
		Timestamp now = Timestamp.from(Instant.now());
		jdbc.sql("""
				insert into account
					(id, username, password_hash, enabled, session_version, created_at, updated_at)
				values (:id, :username, 'synthetic', true, 0, :now, :now)
				""")
			.param("id", accountId)
			.param("username", "knowledge-migration-" + accountId)
			.param("now", now)
			.update();
		jdbc.sql("""
				insert into knowledge_base (id, account_id, name, created_at, updated_at)
				values (:id, :accountId, 'V6 knowledge', :now, :now)
				""")
			.param("id", knowledgeBaseId)
			.param("accountId", accountId)
			.param("now", now)
			.update();
		jdbc.sql("""
				insert into knowledge_document
					(id, knowledge_base_id, account_id, filename, status,
						active_version_id, created_at, updated_at)
				values (:id, :knowledgeBaseId, :accountId, 'v6.txt', 'UPLOADED',
					null, :now, :now)
				""")
			.param("id", documentId)
			.param("knowledgeBaseId", knowledgeBaseId)
			.param("accountId", accountId)
			.param("now", now)
			.update();
		jdbc.sql("""
				insert into knowledge_document_version
					(id, document_id, version_number, content_type, byte_size,
						content_sha256, content_bytes, content_text, status, created_at)
				values (:id, :documentId, 1, 'text/plain', :byteSize,
					repeat('c', 64), :content, 'synthetic V6 knowledge', 'UPLOADED', :now)
				""")
			.param("id", versionId)
			.param("documentId", documentId)
			.param("byteSize", content.length)
			.param("content", content)
			.param("now", now)
			.update();
		UUID legacyGrantId = UUID.randomUUID();
		String legacyGrantLabel = "synthetic-legacy";
		jdbc.sql("""
				insert into live_grant
					(id, grant_key, environment, provider, model, data_policy, state,
						valid_from, expires_at, max_calls, max_input_tokens_per_call,
						max_output_tokens_per_call, max_cost_usd, input_usd_per_token,
						output_usd_per_token, deadline_ms, budget_scope, rate_source,
						rate_verified_on, cache_hit_input_usd_per_token,
						cache_miss_input_usd_per_token, created_at, updated_at)
				values (:id, :grantKey, 'PRODUCT', 'api.deepseek.com', 'deepseek-flash',
					'PRODUCT_NON_SENSITIVE', 'ACTIVE', :now, :expiresAt, 2, 32768, 4096,
					1.00, 0.0000003, 0.0000012, 120000, 'product-global',
					'synthetic-migration-rate', CURRENT_DATE, 0.000000006, 0.0000003,
					:now, :now)
				""")
			.param("id", legacyGrantId)
			.param("grantKey", legacyGrantLabel)
			.param("now", now)
			.param("expiresAt", Timestamp.from(Instant.now().plusSeconds(3600)))
			.update();

		Flyway.configure()
			.dataSource(dataSource)
			.locations("classpath:db/migration")
			.load()
			.migrate();
		assertThat(latestVersion(jdbc)).isEqualTo("8");
		assertThat(jdbc.sql("select to_regclass('public.knowledge_chunk') is not null")
			.query(Boolean.class)
			.single()).isTrue();
		assertThat(jdbc.sql("""
				select count(*) from information_schema.columns
				where table_schema = 'public' and table_name = 'chat_turn_citation'
					and column_name = 'evidence_text'
				""")
			.query(Long.class)
			.single()).isZero();
		assertThat(jdbc.sql("select to_regclass('public.knowledge_base') is not null")
			.query(Boolean.class)
			.single()).isTrue();
		assertThat(jdbc.sql("select extversion from pg_extension where extname = 'vector'")
			.query(String.class)
			.single()).isNotBlank();
		assertThat(jdbc.sql("""
				select content_text from knowledge_document_version where id = :id
				""")
			.param("id", versionId)
			.query(String.class)
			.single()).isEqualTo("synthetic V6 knowledge");
		assertThat(jdbc.sql("""
				select status from knowledge_document where id = :id
				""")
			.param("id", documentId)
			.query(String.class)
			.single()).isEqualTo("UPLOADED");
		assertThat(jdbc.sql("select count(*) from knowledge_chunk")
			.query(Long.class)
			.single()).isZero();
		assertThat(jdbc.sql("""
				select rag_allowed from live_grant where id = :id
				""")
			.param("id", legacyGrantId)
			.query(Boolean.class)
			.single()).isFalse();
	}

	private static String latestVersion(JdbcClient jdbc) {
		return jdbc.sql("""
				select version from flyway_schema_history
				where success order by installed_rank desc limit 1
				""").query(String.class).single();
	}

}
