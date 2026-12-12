package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("REL-11 standard PostgreSQL backup and isolated restore")
class PostgresBackupRestoreTests {

	private static final String PASSWORD = "synthetic-test-password";
	private static final UUID ALICE_ID = UUID.randomUUID();
	private static final UUID BOB_ID = UUID.randomUUID();
	private static final UUID CONVERSATION_ID = UUID.randomUUID();
	private static final UUID SUCCESS_RUN_ID = UUID.randomUUID();
	private static final UUID UNKNOWN_RUN_ID = UUID.randomUUID();
	private static final UUID RUNNING_RUN_ID = UUID.randomUUID();
	private static final UUID GRANT_ID = UUID.randomUUID();
	private static final UUID OLD_INSTANCE_ID = UUID.randomUUID();
	private static final UUID KNOWLEDGE_BASE_ID = UUID.randomUUID();
	private static final UUID KNOWLEDGE_DOCUMENT_ID = UUID.randomUUID();
	private static final UUID KNOWLEDGE_VERSION_ID = UUID.randomUUID();
	private static final UUID KNOWLEDGE_CHUNK_ID = UUID.randomUUID();
	private static final String KNOWLEDGE_TEXT = "Synthetic restored knowledge";
	private static final Path DUMP = createDump();
	private static final String RESTORED_URL = createRestoredDatabase();

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private DataSource dataSource;

	@DynamicPropertySource
	static void restoredDatabaseProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> RESTORED_URL);
		registry.add("spring.datasource.username", PostgresTestSupport::username);
		registry.add("spring.datasource.password", PostgresTestSupport::password);
	}

	@Test
	void validatesLoginIsolationHistoryBudgetAndRecoveryAfterRealRestore() throws Exception {
		Flyway.configure()
			.dataSource(RESTORED_URL, PostgresTestSupport.username(), PostgresTestSupport.password())
			.locations("classpath:db/migration")
			.load()
			.validate();
		assertThat(jdbc.sql("select version from flyway_schema_history where success order by installed_rank desc limit 1")
			.query(String.class)
			.single()).isEqualTo("7");
		assertThat(jdbc.sql("""
				select count(*) from pg_extension where extname = 'vector'
				""").query(Integer.class).single()).isEqualTo(1);
		assertThat(jdbc.sql("""
				select count(*)
				from information_schema.columns
				where table_schema = 'public' and table_name = 'live_grant'
					and column_name = 'revoked_at'
				""").query(Integer.class).single()).isEqualTo(1);
		assertThat(jdbc.sql("""
				select count(*)
				from pg_trigger
				where tgname = 'live_grant_revocation_guard' and not tgisinternal
				""").query(Integer.class).single()).isEqualTo(1);
		assertThat(jdbc.sql("""
				select count(*)
				from pg_constraint
				where conname = 'live_grant_revocation_fact'
				""").query(Integer.class).single()).isEqualTo(1);

		ChatTestSupport.LoginResult alice = ChatTestSupport.login(mockMvc, objectMapper, "backup-alice",
				PASSWORD);
		assertThat(alice.result().getResponse().getStatus()).isEqualTo(200);
		ChatTestSupport.LoginResult bob = ChatTestSupport.login(mockMvc, objectMapper, "backup-bob",
				PASSWORD);
		assertThat(bob.result().getResponse().getStatus()).isEqualTo(200);

		MvcResult history = mockMvc.perform(get("/api/conversations/{id}/turns", CONVERSATION_ID)
				.header(HttpHeaders.HOST, ChatTestSupport.HOST)
				.session(alice.session()))
			.andExpect(status().isOk())
			.andReturn();
		assertThat(history.getResponse().getContentAsString(StandardCharsets.UTF_8))
			.contains("Synthetic restored question")
			.contains("Synthetic restored answer");

		mockMvc.perform(get("/api/conversations/{id}/turns", CONVERSATION_ID)
				.header(HttpHeaders.HOST, ChatTestSupport.HOST)
				.session(bob.session()))
			.andExpect(status().isNotFound());

		mockMvc.perform(get("/api/knowledge-bases/{id}", KNOWLEDGE_BASE_ID)
				.header(HttpHeaders.HOST, ChatTestSupport.HOST)
				.session(alice.session()))
			.andExpect(status().isOk());
		MvcResult source = mockMvc.perform(get(
				"/api/knowledge-bases/{kb}/documents/{doc}/source",
				KNOWLEDGE_BASE_ID, KNOWLEDGE_DOCUMENT_ID)
				.header(HttpHeaders.HOST, ChatTestSupport.HOST)
				.session(alice.session()))
			.andExpect(status().isOk())
			.andReturn();
		assertThat(source.getResponse().getContentAsString(StandardCharsets.UTF_8))
			.isEqualTo(KNOWLEDGE_TEXT);
		assertThat(jdbc.sql("""
				select content_text, vector_dims(embedding)
				from knowledge_chunk where id = :id
				""")
			.param("id", KNOWLEDGE_CHUNK_ID)
			.query((rs, row) -> new RestoredChunk(rs.getString("content_text"),
					rs.getInt("vector_dims")))
			.single())
			.isEqualTo(new RestoredChunk(KNOWLEDGE_TEXT, 1024));
		mockMvc.perform(get("/api/knowledge-bases/{id}", KNOWLEDGE_BASE_ID)
				.header(HttpHeaders.HOST, ChatTestSupport.HOST)
				.session(bob.session()))
			.andExpect(status().isNotFound());
		mockMvc.perform(get("/api/knowledge-bases/{kb}/documents/{doc}/source",
				KNOWLEDGE_BASE_ID, KNOWLEDGE_DOCUMENT_ID)
				.header(HttpHeaders.HOST, ChatTestSupport.HOST)
				.session(bob.session()))
			.andExpect(status().isNotFound());

		assertThat(jdbc.sql("select state from live_grant where id = :id")
			.param("id", GRANT_ID)
			.query(String.class)
			.single()).isEqualTo("FROZEN");
		assertThat(jdbc.sql("""
				select usage_state, cost_state, reserved_cost_usd, actual_cost_usd
				from model_attempt where run_id = :runId
				""")
			.param("runId", UNKNOWN_RUN_ID)
			.query((rs, row) -> new UnknownAttempt(rs.getString("usage_state"),
					rs.getString("cost_state"), rs.getBigDecimal("reserved_cost_usd"),
					rs.getBigDecimal("actual_cost_usd")))
			.single())
			.satisfies(attempt -> {
				assertThat(attempt.usageState()).isEqualTo("UNKNOWN");
				assertThat(attempt.costState()).isEqualTo("UNKNOWN");
				assertThat(attempt.reservedCost()).isPositive();
				assertThat(attempt.actualCost()).isNull();
			});
		assertThat(jdbc.sql("select status from chat_run where id = :id")
			.param("id", RUNNING_RUN_ID)
			.query(String.class)
			.single()).isEqualTo("FAILED");
		assertThat(jdbc.sql("select count(*) from model_attempt where run_id = :id")
			.param("id", RUNNING_RUN_ID)
			.query(Integer.class)
			.single()).isZero();
		assertThat(jdbc.sql("""
				select instance_id
				from ragent_runtime.instance_occupancy where id = 1
				""")
			.query(UUID.class)
			.single()).isEqualTo(OLD_INSTANCE_ID);

		InstanceOccupancyStore occupancy = new InstanceOccupancyStore(dataSource);
		try (var connection = dataSource.getConnection()) {
			assertThatThrownBy(() -> occupancy.claim(connection, UUID.randomUUID(),
					Instant.now()))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("occupancy is still active");
		}
		occupancy.releaseForMaintenance(OLD_INSTANCE_ID);
		assertThat(jdbc.sql("select count(*) from ragent_runtime.instance_occupancy")
			.query(Integer.class)
			.single()).isZero();
		UUID replacementInstanceId = UUID.randomUUID();
		try (var connection = dataSource.getConnection()) {
			occupancy.claim(connection, replacementInstanceId, Instant.now());
			assertThat(occupancy.current(connection)).contains(replacementInstanceId);
		}
		assertThat(jdbc.sql("select state from product_budget_guard where id = 1")
			.query(String.class)
			.single()).isEqualTo("FROZEN");
		assertThat(jdbc.sql("select count(*) from model_attempt where usage_state = 'UNKNOWN'")
			.query(Integer.class)
			.single()).isEqualTo(1);
	}

	@AfterAll
	static void removeDump() throws IOException {
		Files.deleteIfExists(DUMP);
	}

	private static Path createDump() {
		try {
			String sourceUrl = PostgresTestSupport.createIsolatedDatabase("f12_backup_source");
			Flyway.configure()
				.dataSource(sourceUrl, PostgresTestSupport.username(), PostgresTestSupport.password())
				.locations("classpath:db/migration")
				.load()
				.migrate();
			seedSource(sourceUrl);
			Path dump = Files.createTempFile("ragent-next-backup-", ".dump");
			runTool("pg_dump", "--format=custom", "--no-owner", "--no-privileges",
					"--file=" + dump, "--dbname=" + postgresUri(sourceUrl));
			if (Files.size(dump) == 0) {
				throw new IllegalStateException("pg_dump produced an empty backup");
			}
			return dump;
		}
		catch (IOException exception) {
			throw new ExceptionInInitializerError(exception);
		}
	}

	private static String createRestoredDatabase() {
		try {
			String restoredUrl = PostgresTestSupport.createIsolatedDatabase("f12_backup_restore");
			runTool("pg_restore", "--exit-on-error", "--no-owner", "--no-privileges",
					"--dbname=" + postgresUri(restoredUrl), DUMP.toString());
			applyRestoreSafetyPolicy(restoredUrl);
			return restoredUrl;
		}
		catch (IOException exception) {
			throw new ExceptionInInitializerError(exception);
		}
	}

	private static void seedSource(String jdbcUrl) {
		try (var connection = java.sql.DriverManager.getConnection(jdbcUrl,
				PostgresTestSupport.username(), PostgresTestSupport.password())) {
			Instant now = Instant.now();
			try (var statement = connection.prepareStatement("""
					insert into account
						(id, username, password_hash, enabled, session_version, created_at, updated_at)
					values (?, ?, ?, true, 0, ?, ?), (?, ?, ?, true, 0, ?, ?)
					""")) {
				statement.setObject(1, ALICE_ID);
				statement.setString(2, "backup-alice");
				statement.setString(3, PostgresIntegrationTest.TEST_PASSWORD_HASH);
				statement.setTimestamp(4, Timestamp.from(now));
				statement.setTimestamp(5, Timestamp.from(now));
				statement.setObject(6, BOB_ID);
				statement.setString(7, "backup-bob");
				statement.setString(8, PostgresIntegrationTest.TEST_PASSWORD_HASH);
				statement.setTimestamp(9, Timestamp.from(now));
				statement.setTimestamp(10, Timestamp.from(now));
				statement.executeUpdate();
			}
			try (var statement = connection.prepareStatement("""
					insert into conversation
						(id, account_id, title, history_code_points, created_at, updated_at, mode)
					values (?, ?, ?, ?, ?, ?, 'FAKE')
					""")) {
				statement.setObject(1, CONVERSATION_ID);
				statement.setObject(2, ALICE_ID);
				statement.setString(3, "Restored history");
				statement.setInt(4, 50);
				statement.setTimestamp(5, Timestamp.from(now));
				statement.setTimestamp(6, Timestamp.from(now));
				statement.executeUpdate();
			}
			byte[] knowledgeBytes = KNOWLEDGE_TEXT.getBytes(StandardCharsets.UTF_8);
			try (var statement = connection.prepareStatement("""
					insert into knowledge_base
						(id, account_id, name, created_at, updated_at)
					values (?, ?, 'Restored knowledge', ?, ?)
					""")) {
				statement.setObject(1, KNOWLEDGE_BASE_ID);
				statement.setObject(2, ALICE_ID);
				statement.setTimestamp(3, Timestamp.from(now));
				statement.setTimestamp(4, Timestamp.from(now));
				statement.executeUpdate();
			}
			try (var statement = connection.prepareStatement("""
					insert into knowledge_document
						(id, knowledge_base_id, account_id, filename, status,
							active_version_id, created_at, updated_at)
					values (?, ?, ?, 'restored.txt', 'UPLOADED', null, ?, ?)
					""")) {
				statement.setObject(1, KNOWLEDGE_DOCUMENT_ID);
				statement.setObject(2, KNOWLEDGE_BASE_ID);
				statement.setObject(3, ALICE_ID);
				statement.setTimestamp(4, Timestamp.from(now));
				statement.setTimestamp(5, Timestamp.from(now));
				statement.executeUpdate();
			}
			try (var statement = connection.prepareStatement("""
					insert into knowledge_document_version
						(id, document_id, version_number, content_type, byte_size,
							content_sha256, content_bytes, content_text, status, created_at,
							updated_at)
					values (?, ?, 1, 'text/plain', ?, ?, ?, ?, 'UPLOADED', ?, ?)
					""")) {
				statement.setObject(1, KNOWLEDGE_VERSION_ID);
				statement.setObject(2, KNOWLEDGE_DOCUMENT_ID);
				statement.setInt(3, knowledgeBytes.length);
				statement.setString(4, sha256(knowledgeBytes));
				statement.setBytes(5, knowledgeBytes);
				statement.setString(6, KNOWLEDGE_TEXT);
				statement.setTimestamp(7, Timestamp.from(now));
				statement.setTimestamp(8, Timestamp.from(now));
				statement.executeUpdate();
			}
			try (var statement = connection.prepareStatement("""
					update knowledge_document
					set active_version_id = ?, status = 'READY' where id = ?
					""")) {
				statement.setObject(1, KNOWLEDGE_VERSION_ID);
				statement.setObject(2, KNOWLEDGE_DOCUMENT_ID);
				statement.executeUpdate();
			}
			try (var statement = connection.prepareStatement("""
					insert into knowledge_chunk
						(id, version_id, chunk_index, content_text, start_offset, end_offset,
							embedding, created_at)
					values (?, ?, 0, ?, 0, ?, cast(? as vector), ?)
					""")) {
				statement.setObject(1, KNOWLEDGE_CHUNK_ID);
				statement.setObject(2, KNOWLEDGE_VERSION_ID);
				statement.setString(3, KNOWLEDGE_TEXT);
				statement.setInt(4, KNOWLEDGE_TEXT.codePointCount(0, KNOWLEDGE_TEXT.length()));
				statement.setString(5, oneHotVector());
				statement.setTimestamp(6, Timestamp.from(now));
				statement.executeUpdate();
			}
			try (var statement = connection.prepareStatement("""
					update knowledge_document_version
					set status = 'READY',
						embedding_provider = 'local',
						embedding_model = 'synthetic-hash-embedding',
						embedding_model_digest = 'synthetic-v1',
						embedding_dimension = 1024,
						embedding_input_strategy = 'test',
						chunk_count = 1,
						updated_at = ?
					where id = ?
					""")) {
				statement.setTimestamp(1, Timestamp.from(now));
				statement.setObject(2, KNOWLEDGE_VERSION_ID);
				statement.executeUpdate();
			}
			insertRun(connection, SUCCESS_RUN_ID, "SUCCEEDED", now.minusSeconds(20), now.minusSeconds(10));
			insertRun(connection, UNKNOWN_RUN_ID, "FAILED", now.minusSeconds(8), now.minusSeconds(7));
			insertRun(connection, RUNNING_RUN_ID, "RUNNING", now.minusSeconds(1), null);
			try (var statement = connection.prepareStatement("""
					insert into chat_turn
						(conversation_id, run_id, sequence, user_message, assistant_message, created_at)
					values (?, ?, 1, ?, ?, ?)
					""")) {
				statement.setObject(1, CONVERSATION_ID);
				statement.setObject(2, SUCCESS_RUN_ID);
				statement.setString(3, "Synthetic restored question");
				statement.setString(4, "Synthetic restored answer");
				statement.setTimestamp(5, Timestamp.from(now));
				statement.executeUpdate();
			}
			try (var statement = connection.prepareStatement("""
					insert into live_grant
						(id, grant_key, environment, provider, model, data_policy, state,
							valid_from, expires_at, max_calls, max_input_tokens_per_call,
							max_output_tokens_per_call, max_cost_usd, input_usd_per_token,
							output_usd_per_token, deadline_ms, budget_scope, rate_source,
							rate_verified_on, cache_hit_input_usd_per_token,
							cache_miss_input_usd_per_token, created_at, updated_at)
					values (?, 'backup-product', 'PRODUCT', 'api.deepseek.com', 'deepseek-flash',
						'PRODUCT_NON_SENSITIVE', 'ACTIVE', ?, ?, 2, 32768, 4096, 1.00,
						0.0000003, 0.0000012, 120000, 'product-global',
						'https://api-docs.deepseek.com/quick_start/pricing/', CURRENT_DATE,
						0.000000006, 0.0000003, ?, ?)
					""")) {
				statement.setObject(1, GRANT_ID);
				statement.setTimestamp(2, Timestamp.from(now.minusSeconds(60)));
				statement.setTimestamp(3, Timestamp.from(now.plusSeconds(3600)));
				statement.setTimestamp(4, Timestamp.from(now));
				statement.setTimestamp(5, Timestamp.from(now));
				statement.executeUpdate();
			}
			try (var statement = connection.createStatement()) {
				statement.execute("create schema if not exists ragent_runtime");
				statement.execute("""
						create table ragent_runtime.instance_occupancy (
							id smallint primary key,
							instance_id uuid not null,
							acquired_at timestamptz not null,
							constraint instance_occupancy_singleton check (id = 1)
						)
						""");
				statement.execute("""
						insert into ragent_runtime.instance_occupancy (id, instance_id, acquired_at)
						values (1, '""" + OLD_INSTANCE_ID + "', now())");
			}
			try (var statement = connection.prepareStatement("""
					insert into model_attempt
						(id, run_id, grant_id, mode, provider, model, dispatch_state,
							possible_dispatch_at, dispatch_started_at, provider_result,
							usage_state, cost_state, reserved_input_tokens, reserved_output_tokens,
							reserved_cost_usd, input_usd_per_token, output_usd_per_token,
							cache_hit_input_usd_per_token, cache_miss_input_usd_per_token,
							created_at, updated_at, settled_at)
					values (?, ?, ?, 'LIVE', 'api.deepseek.com', 'deepseek-flash', 'FINISHED',
						?, ?, 'UNKNOWN', 'UNKNOWN', 'UNKNOWN', 100, 4096, 0.005000000000,
						0.0000003, 0.0000012, 0.000000006, 0.0000003, ?, ?, ?)
					""")) {
				statement.setObject(1, UUID.randomUUID());
				statement.setObject(2, UNKNOWN_RUN_ID);
				statement.setObject(3, GRANT_ID);
				statement.setTimestamp(4, Timestamp.from(now.minusSeconds(8)));
				statement.setTimestamp(5, Timestamp.from(now.minusSeconds(8)));
				statement.setTimestamp(6, Timestamp.from(now));
				statement.setTimestamp(7, Timestamp.from(now));
				statement.setTimestamp(8, Timestamp.from(now));
				statement.executeUpdate();
			}
		}
		catch (Exception exception) {
			throw new IllegalStateException("Unable to seed synthetic backup database", exception);
		}
	}

	private static void insertRun(java.sql.Connection connection, UUID runId, String status,
			Instant startedAt, Instant endedAt) throws Exception {
		try (var statement = connection.prepareStatement("""
				insert into chat_run
					(id, conversation_id, account_id, account_version, request_fingerprint,
						status, failure_code, started_at, ended_at, worker_exited_at, instance_id)
				values (?, ?, ?, 0, ?, ?, ?, ?, ?, ?, ?)
				""")) {
			statement.setObject(1, runId);
			statement.setObject(2, CONVERSATION_ID);
			statement.setObject(3, ALICE_ID);
			statement.setString(4, "a".repeat(64));
			statement.setString(5, status);
			statement.setString(6, "UNKNOWN".equals(status) ? "provider_unknown" : null);
			statement.setTimestamp(7, Timestamp.from(startedAt));
			statement.setTimestamp(8, endedAt == null ? null : Timestamp.from(endedAt));
			statement.setTimestamp(9, endedAt == null ? null : Timestamp.from(endedAt));
			statement.setObject(10, ChatStore.UNBOUND_INSTANCE_ID);
			statement.executeUpdate();
		}
	}

	private static void applyRestoreSafetyPolicy(String jdbcUrl) {
		try (var connection = java.sql.DriverManager.getConnection(jdbcUrl,
				PostgresTestSupport.username(), PostgresTestSupport.password())) {
			connection.setAutoCommit(false);
			try (var statement = connection.createStatement()) {
				statement.executeUpdate("""
						update model_attempt a
						set provider_result = 'UNKNOWN', dispatch_state = 'FINISHED',
							settled_at = coalesce(settled_at, now()), updated_at = now()
						from chat_run r
						where r.id = a.run_id and r.status = 'RUNNING' and a.provider_result is null
						""");
				statement.executeUpdate("""
						update chat_run r
						set status = 'FAILED',
							failure_code = case when exists
								(select 1 from model_attempt a where a.run_id = r.id)
								then 'restore_after_possible_dispatch'
								else 'restore_before_dispatch' end,
							ended_at = now(), recovered_at = now()
						where r.status = 'RUNNING'
						""");
				statement.executeUpdate("""
						update chat_run set recovered_at = now()
						where status <> 'RUNNING' and worker_exited_at is null and recovered_at is null
						""");
				statement.executeUpdate("""
						update live_grant
						set state = 'FROZEN',
							state_reason = 'Restored backup requires explicit authorization review',
							updated_at = now()
						where environment = 'PRODUCT' and state = 'ACTIVE'
						""");
				statement.executeUpdate("""
						update product_budget_guard
						set state = 'FROZEN',
							state_reason = 'Restored backup requires explicit fee and authorization review',
							updated_at = now()
						where id = 1
						""");
			}
			connection.commit();
		}
		catch (Exception exception) {
			throw new IllegalStateException("Unable to apply restore safety policy", exception);
		}
	}

	private static void runTool(String... command) throws IOException {
		ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
		builder.environment().put("PGUSER", PostgresTestSupport.username());
		builder.environment().put("PGPASSWORD", PostgresTestSupport.password());
		Process process = builder.start();
		ChildProcessOutput output = new ChildProcessOutput(process);
		try {
			if (!process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) {
				throw new IllegalStateException(command[0] + " timed out");
			}
			output.awaitComplete(java.time.Duration.ofSeconds(2));
		}
		catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(command[0] + " was interrupted", exception);
		}
		finally {
			if (process.isAlive()) {
				process.descendants().forEach(ProcessHandle::destroyForcibly);
				process.destroyForcibly();
				try {
					if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
						throw new IllegalStateException(
								"Unable to terminate " + command[0] + " process " + process.pid());
					}
				}
				catch (InterruptedException exception) {
					Thread.currentThread().interrupt();
					throw new IllegalStateException(
							"Interrupted while terminating " + command[0], exception);
				}
			}
			output.close();
		}
		IOException outputFailure = output.failure();
		if (outputFailure != null) {
			throw new IllegalStateException("Unable to read " + command[0] + " output",
					outputFailure);
		}
		String captured = output.snapshot();
		if (process.exitValue() != 0) {
			throw new IllegalStateException(command[0] + " failed: " + captured);
		}
	}

	private static String postgresUri(String jdbcUrl) {
		return jdbcUrl.substring("jdbc:".length());
	}

	private static String sha256(byte[] content) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
		}
		catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException("SHA-256 is not available", exception);
		}
	}

	private static String oneHotVector() {
		StringBuilder vector = new StringBuilder(1024 * 2).append("[1");
		for (int index = 1; index < 1024; index++) {
			vector.append(",0");
		}
		return vector.append(']').toString();
	}

	private record UnknownAttempt(String usageState, String costState, BigDecimal reservedCost,
			BigDecimal actualCost) {
	}

	private record RestoredChunk(String text, int dimension) {
	}
}
