package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import dev.ragent.next.RagentNextApplication;
import dev.ragent.next.identity.AccountPrincipal;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;

@Timeout(60)
class DispatchOwnershipRaceTests {

	private static final DeterministicOpenAiStub STUB = startStub();
	private static final AtomicReference<GateMode> MODE = new AtomicReference<>(GateMode.PASS);
	private static final AtomicReference<PrepareGate> GATE = new AtomicReference<>();

	private ConfigurableApplicationContext context;

	@AfterEach
	void closeContext() {
		MODE.set(GateMode.PASS);
		PrepareGate gate = GATE.getAndSet(null);
		if (gate != null) {
			gate.release();
		}
		if (context != null) {
			context.close();
		}
	}

	@AfterAll
	static void closeStub() {
		STUB.close();
	}

	@Test
	void lockLossAfterCommittedT2PreventsTheHttpCallAndRetainsTheReservation() throws Exception {
		String databaseUrl = PostgresTestSupport.createIsolatedDatabase("ragent_dispatch_fence");
		MODE.set(GateMode.BLOCK_AFTER_COMMIT);
		PrepareGate gate = new PrepareGate();
		GATE.set(gate);
		context = startWeb(databaseUrl, 8);
		JdbcClient jdbc = JdbcClient.create(dataSource(databaseUrl));
		insertAccount(jdbc);
		STUB.reset(successScenario());
		ChatService chatService = context.getBean(ChatService.class);
		SingleInstanceGuard guard = context.getBean(SingleInstanceGuard.class);
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();

		chatService.start(account(), new ChatRequest(conversationId, runId, true,
				"Synthetic T2 committed then lost"));
		assertThat(gate.awaitCommitted()).isTrue();
		terminateBackend(guard.lockBackendPid());
		await(() -> !guard.isReady(), Duration.ofSeconds(5));
		gate.release();
		await(() -> !context.getBean(ChatStore.class)
			.hasActiveExecution(PostgresIntegrationTest.TEST_ACCOUNT_ID, conversationId),
				Duration.ofSeconds(5));

		assertThat(STUB.requestCount()).isZero();
		assertThat(jdbc.sql("select count(*) from model_attempt where run_id = :runId")
			.param("runId", runId)
			.query(Integer.class)
			.single()).isEqualTo(1);
		assertThat(jdbc.sql("""
				select dispatch_started_at, provider_result, reserved_cost_usd
				from model_attempt where run_id = :runId
				""")
			.param("runId", runId)
			.query((rs, row) -> new ReservationMarker(
					rs.getTimestamp("dispatch_started_at") != null,
					rs.getString("provider_result"), rs.getBigDecimal("reserved_cost_usd")))
			.single()).satisfies(marker -> {
				assertThat(marker.started()).isFalse();
				assertThat(marker.providerResult()).isEqualTo("UNKNOWN");
				assertThat(marker.reservedCost()).isPositive();
			});
	}

	@Test
	void t2FailureAndCommittedResultUncertaintyNeverReachHttp() throws Exception {
		String databaseUrl = PostgresTestSupport.createIsolatedDatabase("ragent_dispatch_commit");
		context = startWeb(databaseUrl, 8);
		JdbcClient jdbc = JdbcClient.create(dataSource(databaseUrl));
		insertAccount(jdbc);
		STUB.reset(successScenario());
		ChatService chatService = context.getBean(ChatService.class);

		MODE.set(GateMode.FAIL_BEFORE_COMMIT);
		UUID failedRun = UUID.randomUUID();
		UUID failedConversation = UUID.randomUUID();
		chatService.start(account(), new ChatRequest(failedConversation, failedRun, true,
				"Synthetic T2 failure"));
		await(() -> runFailed(jdbc, failedRun), Duration.ofSeconds(5));
		assertThat(attemptCount(jdbc, failedRun)).isZero();
		assertThat(STUB.requestCount()).isZero();

		MODE.set(GateMode.THROW_AFTER_COMMIT);
		UUID uncertainRun = UUID.randomUUID();
		UUID uncertainConversation = UUID.randomUUID();
		chatService.start(account(), new ChatRequest(uncertainConversation, uncertainRun, true,
				"Synthetic T2 uncertain commit"));
		await(() -> runFailed(jdbc, uncertainRun), Duration.ofSeconds(5));
		assertThat(attemptCount(jdbc, uncertainRun)).isEqualTo(1);
		assertThat(STUB.requestCount()).isZero();
	}

	@Test
	void concurrentT2ReservationAllowsOnlyOneHttpDispatch() throws Exception {
		String databaseUrl = PostgresTestSupport.createIsolatedDatabase("ragent_dispatch_budget");
		context = startWeb(databaseUrl, 1);
		JdbcClient jdbc = JdbcClient.create(dataSource(databaseUrl));
		insertAccount(jdbc);
		STUB.reset(successScenario());
		ChatService chatService = context.getBean(ChatService.class);
		UUID firstConversation = UUID.randomUUID();
		UUID secondConversation = UUID.randomUUID();
		ExecutorService callers = Executors.newFixedThreadPool(2);
		CountDownLatch ready = new CountDownLatch(2);
		CountDownLatch start = new CountDownLatch(1);
		CountDownLatch admitted = new CountDownLatch(2);
		try {
			for (UUID conversationId : List.of(firstConversation, secondConversation)) {
				callers.submit(() -> {
					ready.countDown();
					start.await();
					chatService.start(account(), new ChatRequest(conversationId, UUID.randomUUID(),
							true, "Synthetic concurrent T2 " + conversationId));
					admitted.countDown();
					return null;
				});
			}
			assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
			start.countDown();
			assertThat(admitted.await(5, TimeUnit.SECONDS)).isTrue();
			await(() -> STUB.requestCount() == 1
					&& !context.getBean(ChatStore.class)
						.hasActiveExecution(PostgresIntegrationTest.TEST_ACCOUNT_ID, firstConversation)
					&& !context.getBean(ChatStore.class)
						.hasActiveExecution(PostgresIntegrationTest.TEST_ACCOUNT_ID, secondConversation),
					Duration.ofSeconds(10));
		}
		finally {
			callers.shutdownNow();
		}
		assertThat(STUB.requestCount()).isEqualTo(1);
		assertThat(jdbc.sql("select count(*) from model_attempt").query(Integer.class).single())
			.isEqualTo(1);
	}

	private ConfigurableApplicationContext startWeb(String databaseUrl, int maxCalls) {
		return new SpringApplicationBuilder(RagentNextApplication.class,
				DispatchTestConfiguration.class)
			.web(WebApplicationType.SERVLET)
			.run("--spring.profiles.active=dispatch-race-test",
					"--server.port=0",
					"--spring.datasource.url=" + databaseUrl,
					"--spring.datasource.username=" + PostgresTestSupport.username(),
					"--spring.datasource.password=" + PostgresTestSupport.password(),
					"--app.chat.mode=stub",
					"--app.chat.chunk-delay=0ms",
					"--app.chat.deadline=5s",
					"--app.chat.revocation-observation-interval=50ms",
					"--app.runtime.instance-lock-check-interval=50ms",
					"--app.runtime.shutdown-timeout=3s",
					"--app.chat.stub.base-url=" + STUB.baseUrl(),
					"--app.chat.stub.allowed-host=127.0.0.1",
					"--app.chat.stub.model=deepseek-flash",
					"--app.chat.stub.dummy-key=dummy-local-key",
					"--app.chat.stub.grant-key=dispatch-race-stub",
					"--app.chat.stub.max-calls=" + maxCalls,
					"--app.chat.stub.max-input-tokens=4096",
					"--app.chat.stub.max-output-tokens=512",
					"--app.chat.stub.max-cost-usd=1.00",
					"--app.chat.stub.input-usd-per-token=0.000001",
					"--app.chat.stub.output-usd-per-token=0.000002",
					"--app.chat.stub.connect-timeout=2s",
					"--app.chat.stub.response-timeout=3s");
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

	private static DriverManagerDataSource dataSource(String databaseUrl) {
		DriverManagerDataSource dataSource = new DriverManagerDataSource(databaseUrl,
				PostgresTestSupport.username(), PostgresTestSupport.password());
		dataSource.setDriverClassName("org.postgresql.Driver");
		return dataSource;
	}

	private static void insertAccount(JdbcClient jdbc) {
		jdbc.sql("""
				insert into account (id, username, password_hash, enabled, created_at, updated_at)
				values (:id, :username, :hash, true, :now, :now)
				on conflict (id) do nothing
				""")
			.param("id", PostgresIntegrationTest.TEST_ACCOUNT_ID)
			.param("username", PostgresIntegrationTest.TEST_USERNAME)
			.param("hash", PostgresIntegrationTest.TEST_PASSWORD_HASH)
			.param("now", Timestamp.from(Instant.now()))
			.update();
	}

	private static AccountPrincipal account() {
		return new AccountPrincipal(PostgresIntegrationTest.TEST_ACCOUNT_ID,
				PostgresIntegrationTest.TEST_USERNAME, PostgresIntegrationTest.TEST_PASSWORD_HASH,
				true, 0);
	}

	private static int attemptCount(JdbcClient jdbc, UUID runId) {
		return jdbc.sql("select count(*) from model_attempt where run_id = :runId")
			.param("runId", runId)
			.query(Integer.class)
			.single();
	}

	private static boolean runFailed(JdbcClient jdbc, UUID runId) {
		return jdbc.sql("select status = 'FAILED' from chat_run where id = :runId")
			.param("runId", runId)
			.query(Boolean.class)
			.optional()
			.orElse(false);
	}

	private static void await(BooleanSupplier condition, Duration timeout) throws Exception {
		long deadline = System.nanoTime() + timeout.toNanos();
		while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
			Thread.sleep(25);
		}
		assertThat(condition.getAsBoolean()).isTrue();
	}

	private static DeterministicOpenAiStub.Scenario successScenario() {
		return (exchange, request) -> DeterministicOpenAiStub.sse(exchange,
				List.of(DeterministicOpenAiStub.roleChunk(),
						DeterministicOpenAiStub.textChunk("Synthetic dispatch"),
						DeterministicOpenAiStub.stopChunkWithUsage(), "[DONE]"));
	}

	private static DeterministicOpenAiStub startStub() {
		try {
			return DeterministicOpenAiStub.start((exchange, request) ->
					DeterministicOpenAiStub.fail(exchange, 500, "not_configured"));
		}
		catch (IOException exception) {
			throw new ExceptionInInitializerError(exception);
		}
	}

	private enum GateMode {
		PASS,
		BLOCK_AFTER_COMMIT,
		FAIL_BEFORE_COMMIT,
		THROW_AFTER_COMMIT
	}

	@TestConfiguration
	static class DispatchTestConfiguration {

		@Bean
		@Primary
		GatedChatStore gatedChatStore(JdbcClient jdbc, PlatformTransactionManager transactionManager,
				ChatProperties properties, Clock clock) {
			return new GatedChatStore(jdbc, transactionManager, properties, clock);
		}
	}

	static final class GatedChatStore extends JdbcChatStore {

		GatedChatStore(JdbcClient jdbc, PlatformTransactionManager transactionManager,
				ChatProperties properties, Clock clock) {
			super(jdbc, transactionManager, properties, clock);
		}

		@Override
		public ChatStore.DispatchAttempt prepareAttempt(ChatStore.AcceptedRun acceptedRun,
				ChatModelClient.ChatModelRequest request,
				ChatModelClient.DispatchProfile dispatchProfile) {
			if (MODE.get() == GateMode.FAIL_BEFORE_COMMIT) {
				throw new IllegalStateException("Synthetic pre-commit failure");
			}
			ChatStore.DispatchAttempt attempt = super.prepareAttempt(acceptedRun, request,
					dispatchProfile);
			if (MODE.get() == GateMode.THROW_AFTER_COMMIT) {
				throw new IllegalStateException("Synthetic uncertain commit result");
			}
			PrepareGate gate = GATE.get();
			if (MODE.get() == GateMode.BLOCK_AFTER_COMMIT && gate != null) {
				gate.committed.countDown();
				gate.awaitRelease();
			}
			return attempt;
		}
	}

	private static final class PrepareGate {

		private final CountDownLatch committed = new CountDownLatch(1);
		private final CountDownLatch released = new CountDownLatch(1);

		private boolean awaitCommitted() throws InterruptedException {
			return committed.await(5, TimeUnit.SECONDS);
		}

		private void awaitRelease() {
			try {
				released.await(10, TimeUnit.SECONDS);
			}
			catch (InterruptedException exception) {
				Thread.currentThread().interrupt();
			}
		}

		private void release() {
			released.countDown();
		}
	}

	private record ReservationMarker(boolean started, String providerResult,
			BigDecimal reservedCost) {
	}
}
