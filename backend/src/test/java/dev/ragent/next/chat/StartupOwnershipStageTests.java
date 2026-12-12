package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import dev.ragent.next.RagentNextApplication;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.callback.BaseCallback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;

@Timeout(180)
class StartupOwnershipStageTests {

	private static final AtomicReference<StageGate> GATE = new AtomicReference<>();
	private static final String STARTUP_EVIDENCE = "Starting RagentNextApplication";

	private ConfigurableApplicationContext context;

	@AfterEach
	void releaseStartup() {
		StageGate gate = GATE.getAndSet(null);
		if (gate != null) {
			gate.release();
		}
		if (context != null) {
			context.close();
		}
	}

	@AfterAll
	static void dropIsolatedDatabases() {
		PostgresTestSupport.dropCreatedDatabases(StartupOwnershipStageTests.class);
	}

	@Test
	void lockLossInsideFlywayBlocksRecoveryReadyAndOverlappingStartup() throws Exception {
		String databaseUrl = PostgresTestSupport.createIsolatedDatabase("ragent_startup_flyway");
		StageGate gate = new StageGate(StartupStage.FLYWAY);
		GATE.set(gate);
		ExecutorService startup = Executors.newSingleThreadExecutor();
		Future<ConfigurableApplicationContext> starting = startup.submit(() -> startGuarded(databaseUrl));
		try {
			assertThat(gate.awaitReached()).isTrue();
			JdbcClient jdbc = JdbcClient.create(dataSource(databaseUrl));
			assertThat(migrationCount(jdbc)).isEqualTo(7);
			UUID runId = insertRunningRun(jdbc);
			int migrations = migrationCount(jdbc);

			terminateBackend(instanceLockPid(jdbc));
			assertBlockedStartupProcess(databaseUrl);
			gate.release();

			assertThatThrownBy(() -> starting.get(60, TimeUnit.SECONDS))
				.hasRootCauseInstanceOf(IllegalStateException.class)
				.hasStackTraceContaining("advisory lock was lost during startup");
			assertThat(migrationCount(jdbc)).isEqualTo(migrations);
			assertThat(jdbc.sql("select status, recovered_at from chat_run where id = :runId")
				.param("runId", runId)
				.query((rs, row) -> new RunMarker(rs.getString("status"),
						rs.getTimestamp("recovered_at") != null))
				.single()).isEqualTo(new RunMarker("RUNNING", false));
			assertThat(currentOccupancy(jdbc)).isPresent();
		}
		finally {
			gate.release();
			closeStarted(starting);
			startup.shutdownNow();
		}
	}

	@Test
	void lockLossAfterRunRecoveryBlocksReadyAndOverlappingStartup() throws Exception {
		String databaseUrl = PostgresTestSupport.createIsolatedDatabase("ragent_startup_recovery");
		JdbcClient jdbc = JdbcClient.create(dataSource(databaseUrl));
		Flyway.configure()
			.dataSource(databaseUrl, PostgresTestSupport.username(), PostgresTestSupport.password())
			.load()
			.migrate();
		UUID runId = insertRunningRun(jdbc);
		StageGate gate = new StageGate(StartupStage.RECOVERY);
		GATE.set(gate);
		ExecutorService startup = Executors.newSingleThreadExecutor();
		Future<ConfigurableApplicationContext> starting = startup.submit(() -> startGuarded(databaseUrl));
		try {
			assertThat(gate.awaitReached()).isTrue();
			assertThat(jdbc.sql("select status, recovered_at from chat_run where id = :runId")
				.param("runId", runId)
				.query((rs, row) -> new RunMarker(rs.getString("status"),
						rs.getTimestamp("recovered_at") != null))
				.single()).isEqualTo(new RunMarker("FAILED", true));
			int migrations = migrationCount(jdbc);

			terminateBackend(instanceLockPid(jdbc));
			assertBlockedStartupProcess(databaseUrl);
			gate.release();

			assertThatThrownBy(() -> starting.get(60, TimeUnit.SECONDS))
				.hasRootCauseInstanceOf(IllegalStateException.class)
				.hasStackTraceContaining("advisory lock was lost during startup");
			assertThat(migrationCount(jdbc)).isEqualTo(migrations);
			assertThat(currentOccupancy(jdbc)).isPresent();
		}
		finally {
			gate.release();
			closeStarted(starting);
			startup.shutdownNow();
		}
	}

	private ConfigurableApplicationContext startGuarded(String databaseUrl) {
		return new SpringApplicationBuilder(RagentNextApplication.class, StartupStageConfiguration.class)
			.web(WebApplicationType.SERVLET)
			.run("--spring.profiles.active=instance-ownership-test",
					"--server.port=0",
					"--spring.datasource.url=" + databaseUrl,
					"--spring.datasource.username=" + PostgresTestSupport.username(),
					"--spring.datasource.password=" + PostgresTestSupport.password(),
					"--app.chat.mode=fake",
					"--app.runtime.instance-lock-check-interval=50ms");
	}

	private void closeStarted(Future<ConfigurableApplicationContext> starting) {
		if (!starting.isDone()) {
			return;
		}
		try {
			starting.get(1, TimeUnit.SECONDS).close();
		}
		catch (Exception exception) {
			// Startup failure is the expected outcome under assertion.
		}
	}

	private static int migrationCount(JdbcClient jdbc) {
		return jdbc.sql("select count(*) from flyway_schema_history")
			.query(Integer.class)
			.single();
	}

	private static UUID insertRunningRun(JdbcClient jdbc) {
		UUID accountId = UUID.randomUUID();
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		UUID instanceId = currentOccupancy(jdbc).orElseGet(UUID::randomUUID);
		Timestamp now = Timestamp.from(Instant.now());
		jdbc.sql("""
				insert into account (id, username, password_hash, enabled, created_at, updated_at)
				values (:id, :username, :hash, true, :now, :now)
				""")
			.param("id", accountId)
			.param("username", "startup-" + accountId)
			.param("hash", PostgresIntegrationTest.TEST_PASSWORD_HASH)
			.param("now", now)
			.update();
		jdbc.sql("""
				insert into conversation
					(id, account_id, title, history_code_points, created_at, updated_at)
				values (:id, :accountId, 'Synthetic startup', 0, :now, :now)
				""")
			.param("id", conversationId)
			.param("accountId", accountId)
			.param("now", now)
			.update();
		jdbc.sql("""
				insert into chat_run
					(id, conversation_id, account_id, account_version, request_fingerprint,
						status, started_at, instance_id)
				values (:id, :conversationId, :accountId, 0, :fingerprint,
					'RUNNING', :now, :instanceId)
				""")
			.param("id", runId)
			.param("conversationId", conversationId)
			.param("accountId", accountId)
			.param("fingerprint", "a".repeat(64))
			.param("now", now)
			.param("instanceId", instanceId)
			.update();
		return runId;
	}

	private static int instanceLockPid(JdbcClient jdbc) {
		return jdbc.sql("""
				select pid from pg_locks
				where locktype = 'advisory'
					and database = (
						select oid from pg_database where datname = current_database()
					)
					and classid = cast(:classId as oid)
					and objid = cast(:objectId as oid)
					and objsubid = 1
					and granted
				""")
			.param("classId", ChatDatabase.INSTANCE_LOCK_KEY >>> 32)
			.param("objectId", ChatDatabase.INSTANCE_LOCK_KEY & 0xffffffffL)
			.query(Integer.class)
			.single();
	}

	private static java.util.Optional<UUID> currentOccupancy(JdbcClient jdbc) {
		if (jdbc.sql("select to_regclass('ragent_runtime.instance_occupancy') is null")
			.query(Boolean.class)
			.single()) {
			return java.util.Optional.empty();
		}
		return jdbc.sql("select instance_id from ragent_runtime.instance_occupancy where id = 1")
			.query(UUID.class)
			.optional();
	}

	private static void terminateBackend(int pid) throws Exception {
		try (Connection connection = DriverManager.getConnection(
				PostgresTestSupport.jdbcUrl(), PostgresTestSupport.username(),
				PostgresTestSupport.password())) {
			try (var statement = connection.prepareStatement("select pg_terminate_backend(?)")) {
				statement.setInt(1, pid);
				try (var result = statement.executeQuery()) {
					assertThat(result.next() && result.getBoolean(1)).isTrue();
				}
			}
		}
	}

	private void assertBlockedStartupProcess(String databaseUrl) throws Exception {
		Path java = Path.of(System.getProperty("java.home"), "bin",
				System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java");
		Process process = new ProcessBuilder(java.toString(), "-cp",
				System.getProperty("java.class.path"), RagentNextApplication.class.getName(),
				"--spring.profiles.active=instance-ownership-test",
				"--spring.main.banner-mode=off",
				"--server.port=0",
				"--spring.datasource.url=" + databaseUrl,
				"--spring.datasource.username=" + PostgresTestSupport.username(),
				"--spring.datasource.password=" + PostgresTestSupport.password(),
				"--app.chat.mode=fake")
			.redirectErrorStream(true)
			.start();
		ChildProcessOutput output = new ChildProcessOutput(process);
		try {
			long startedAt = System.nanoTime();
			Duration timeout = Duration.ofSeconds(60);
			long deadline = startedAt + timeout.toNanos();
			boolean startupObserved = false;
			boolean rejectionObserved = false;
			String lastLine = "";
			while (process.isAlive() && System.nanoTime() < deadline) {
				String line = output.poll(Duration.ofMillis(100));
				if (line == null) {
					continue;
				}
				lastLine = line;
				startupObserved |= line.contains(STARTUP_EVIDENCE);
				rejectionObserved |= line.contains(
						"Previous Ragent Next instance occupancy is still active");
			}
			boolean exited = !process.isAlive();
			if (exited) {
				output.awaitComplete(Duration.ofSeconds(2));
			}
			String captured = output.snapshot();
			startupObserved |= captured.contains(STARTUP_EVIDENCE);
			rejectionObserved |= captured.contains(
					"Previous Ragent Next instance occupancy is still active");
			String diagnostics = """
					childPid=%d
					deadline=%s
					elapsed=%s
					startupObserved=%s
					rejectionObserved=%s
					processExited=%s
					lastLine=%s
					output:
					%s
					""".formatted(process.pid(), timeout,
					Duration.ofNanos(System.nanoTime() - startedAt), startupObserved,
					rejectionObserved, exited, lastLine, captured);
			IOException outputFailure = output.failure();
			if (outputFailure != null) {
				throw new IllegalStateException(
						"Test infrastructure failed while reading child output", outputFailure);
			}
			if (!startupObserved) {
				throw new AssertionError(
						"Child process never produced application startup evidence. "
								+ diagnostics);
			}
			if (!rejectionObserved) {
				throw new AssertionError(
						"Child process did not produce the expected ownership rejection. "
								+ diagnostics);
			}
			if (!exited) {
				throw new AssertionError(
						"Child process did not exit before the test deadline. " + diagnostics);
			}
			assertThat(process.exitValue())
				.as("Rejected child process must exit non-zero; output:%n%s", captured)
				.isNotZero();
		}
		finally {
			if (process.isAlive()) {
				process.descendants().forEach(ProcessHandle::destroyForcibly);
				process.destroyForcibly();
				if (!process.waitFor(5, TimeUnit.SECONDS)) {
					throw new IllegalStateException(
							"Unable to terminate rejected child process " + process.pid());
				}
			}
			output.close();
		}
	}

	private static javax.sql.DataSource dataSource(String databaseUrl) {
		org.springframework.jdbc.datasource.DriverManagerDataSource dataSource =
				new org.springframework.jdbc.datasource.DriverManagerDataSource(databaseUrl,
						PostgresTestSupport.username(), PostgresTestSupport.password());
		dataSource.setDriverClassName("org.postgresql.Driver");
		return dataSource;
	}

	private enum StartupStage {
		FLYWAY,
		RECOVERY
	}

	private static final class StageGate {

		private final StartupStage stage;
		private final CountDownLatch reached = new CountDownLatch(1);
		private final CountDownLatch released = new CountDownLatch(1);

		private StageGate(StartupStage stage) {
			this.stage = stage;
		}

		private boolean awaitReached() throws InterruptedException {
			return reached.await(60, TimeUnit.SECONDS);
		}

		private void reach(StartupStage current) {
			if (stage != current) {
				return;
			}
			reached.countDown();
			try {
				released.await();
			}
			catch (InterruptedException exception) {
				Thread.currentThread().interrupt();
			}
		}

		private void release() {
			released.countDown();
		}
	}

	@TestConfiguration
	static class StartupStageConfiguration {

		@Bean
		@Primary
		GatedRunRecovery gatedRunRecovery(DataSource dataSource, Clock clock) {
			return new GatedRunRecovery(dataSource, clock);
		}

		@Bean
		FlywayConfigurationCustomizer startupFlywayGate() {
			return configuration -> configuration.callbacks(new BaseCallback() {
				@Override
				public boolean supports(Event event, Context context) {
					return event == Event.AFTER_MIGRATE;
				}

				@Override
				public boolean canHandleInTransaction(Event event, Context context) {
					return false;
				}

				@Override
				public void handle(Event event, Context context) {
					StageGate gate = GATE.get();
					if (gate != null) {
						gate.reach(StartupStage.FLYWAY);
					}
				}
			});
		}
	}

	static final class GatedRunRecovery extends RunRecovery {

		GatedRunRecovery(DataSource dataSource, Clock clock) {
			super(dataSource, clock);
		}

		@Override
		void recoverInterruptedRuns() {
			super.recoverInterruptedRuns();
			StageGate gate = GATE.get();
			if (gate != null) {
				gate.reach(StartupStage.RECOVERY);
			}
		}
	}

	private record RunMarker(String status, boolean recovered) {
	}
}
