package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import dev.ragent.next.RagentNextApplication;
import dev.ragent.next.identity.AccountPrincipal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(properties = "app.runtime.instance-lock-check-interval=100ms")
@ActiveProfiles("single-instance-test")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SingleInstanceGuardTests {

	private static final String DATABASE_NAME =
			"ragent_instance_" + UUID.randomUUID().toString().replace("-", "");
	private static final String DATABASE_URL = createIsolatedDatabase();

	@Autowired
	private SingleInstanceGuard guard;

	@Autowired
	private ChatService chatService;

	@Autowired
	private Environment environment;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private DataSource dataSource;

	@DynamicPropertySource
	static void isolatedDatabase(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> DATABASE_URL);
		registry.add("spring.datasource.username", PostgresTestSupport::username);
		registry.add("spring.datasource.password", PostgresTestSupport::password);
	}

	@BeforeEach
	void resetDatabase() {
		jdbc.sql("truncate table model_attempt, chat_turn, chat_run, conversation").update();
		jdbc.sql("delete from live_grant").update();
		jdbc.sql("delete from account where id <> :id")
			.param("id", PostgresIntegrationTest.TEST_ACCOUNT_ID)
			.update();
		jdbc.sql("""
				insert into account (id, username, password_hash, enabled, created_at, updated_at)
				values (:id, :username, :hash, true, :now, :now)
				on conflict (id) do update
				set username = excluded.username,
					password_hash = excluded.password_hash,
					enabled = true,
					session_version = 0,
					updated_at = excluded.updated_at
				""")
			.param("id", PostgresIntegrationTest.TEST_ACCOUNT_ID)
			.param("username", PostgresIntegrationTest.TEST_USERNAME)
			.param("hash", PostgresIntegrationTest.TEST_PASSWORD_HASH)
			.param("now", Timestamp.from(Instant.now()))
			.update();
	}

	@Test
	@Order(1)
	void rejectsASecondWebRuntimeBeforeItCanMigrateOrRecover() {
		assertThat(guard.isReady()).isTrue();

		assertThatThrownBy(() -> new SpringApplicationBuilder(RagentNextApplication.class)
			.web(WebApplicationType.SERVLET)
			.run("--server.port=0",
					"--spring.profiles.active=single-instance-test",
					"--spring.datasource.url="
							+ environment.getRequiredProperty("spring.datasource.url"),
					"--spring.datasource.username="
							+ environment.getRequiredProperty("spring.datasource.username"),
					"--spring.datasource.password="
							+ environment.getRequiredProperty("spring.datasource.password")))
			.hasRootCauseInstanceOf(IllegalStateException.class)
			.hasStackTraceContaining("already owns the database runtime lock");
		assertThat(guard.isReady()).isTrue();
	}

	@Test
	@Order(2)
	void readinessAndShutdownDoNotInvertPermitAndMonitorLocks() throws Exception {
		SingleInstanceGuard readinessFirst = localReadyGuard();
		readinessFirst.requireReady();
		assertThat(readinessFirst.beginShutdown(System.nanoTime() + TimeUnit.SECONDS.toNanos(2)))
			.isTrue();
		readinessFirst.close();

		SingleInstanceGuard shutdownFirst = localReadyGuard();
		CountDownLatch readEntered = new CountDownLatch(1);
		CountDownLatch releaseRead = new CountDownLatch(1);
		ExecutorService executor = Executors.newFixedThreadPool(3);
		try {
			Future<Void> holdingRead = executor.submit(() -> shutdownFirst.withExecutionPermit(() -> {
				readEntered.countDown();
				try {
					releaseRead.await();
				}
				catch (InterruptedException exception) {
					Thread.currentThread().interrupt();
				}
				return null;
			}));
			assertThat(readEntered.await(5, TimeUnit.SECONDS)).isTrue();
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
			Future<Boolean> shutdown = executor.submit(() -> shutdownFirst.beginShutdown(deadline));
			await(() -> !shutdownFirst.isReady(), java.time.Duration.ofSeconds(5));
			Future<Void> readiness = executor.submit(() -> {
				assertThatThrownBy(shutdownFirst::requireReady)
					.isInstanceOf(ChatApiException.class);
				return null;
			});

			releaseRead.countDown();
			assertThat(shutdown.get(2, TimeUnit.SECONDS)).isTrue();
			readiness.get(2, TimeUnit.SECONDS);
			holdingRead.get(2, TimeUnit.SECONDS);
			assertThatThrownBy(shutdownFirst::requireReady)
				.isInstanceOf(ChatApiException.class);
		}
		finally {
			releaseRead.countDown();
			executor.shutdownNow();
			shutdownFirst.close();
		}
	}

	@Test
	@Order(3)
	void lockLossStopsNewDispatchAndMarksTheRuntimeUnavailable() throws Exception {
		assertThat(jdbc.sql("select pg_terminate_backend(:pid)")
			.param("pid", guard.lockBackendPid())
			.query(Boolean.class)
			.single()).isTrue();
		guard.verifyLock();
		assertThat(guard.isReady()).isFalse();

		AccountPrincipal account = new AccountPrincipal(PostgresIntegrationTest.TEST_ACCOUNT_ID,
				PostgresIntegrationTest.TEST_USERNAME, PostgresIntegrationTest.TEST_PASSWORD_HASH,
				true, 0);
		UUID runId = UUID.randomUUID();
		assertThatThrownBy(() -> chatService.start(account,
				new ChatRequest(UUID.randomUUID(), runId, true, "Synthetic lock loss")))
			.isInstanceOfSatisfying(ChatApiException.class, exception -> {
				assertThat(exception.status().value()).isEqualTo(503);
				assertThat(exception.code()).isEqualTo("chat_runtime_unavailable");
			});
		assertThat(jdbc.sql("select count(*) from chat_run where id = :runId")
			.param("runId", runId)
			.query(Integer.class)
			.single()).isZero();
	}

	private SingleInstanceGuard localReadyGuard() {
		SingleInstanceGuard guard = new SingleInstanceGuard(dataSource, false);
		guard.acquireForStartup();
		guard.markReady();
		return guard;
	}

	private static void await(java.util.function.BooleanSupplier condition,
			java.time.Duration timeout) throws Exception {
		long deadline = System.nanoTime() + timeout.toNanos();
		while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
			Thread.sleep(10);
		}
		assertThat(condition.getAsBoolean()).isTrue();
	}

	private static String createIsolatedDatabase() {
		String baseUrl = PostgresTestSupport.jdbcUrl();
		URI uri = URI.create(baseUrl.substring("jdbc:".length()));
		int port = uri.getPort() < 0 ? 5432 : uri.getPort();
		String serverUrl = "jdbc:postgresql://" + uri.getHost() + ":" + port + "/postgres";
		try (Connection connection = DriverManager.getConnection(serverUrl,
				PostgresTestSupport.username(), PostgresTestSupport.password());
				Statement statement = connection.createStatement()) {
			statement.execute("create database " + DATABASE_NAME);
		}
		catch (Exception exception) {
			throw new ExceptionInInitializerError(exception);
		}
		return "jdbc:postgresql://" + uri.getHost() + ":" + port + "/" + DATABASE_NAME;
	}
}
