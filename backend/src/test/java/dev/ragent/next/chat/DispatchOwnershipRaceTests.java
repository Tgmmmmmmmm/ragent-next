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
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import dev.ragent.next.RagentNextApplication;
import dev.ragent.next.identity.AccountPrincipal;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Timeout(60)
class DispatchOwnershipRaceTests {

	private static final long GRANT_INSERT_LOCK_KEY = 0x524147454E544CL;
	private static final DeterministicOpenAiStub STUB = startStub();
	private static final AtomicReference<GateMode> MODE = new AtomicReference<>(GateMode.PASS);
	private static final AtomicReference<PrepareGate> GATE = new AtomicReference<>();
	private static final AtomicReference<StageGate> BEFORE_T2_GATE = new AtomicReference<>();
	private static final AtomicReference<UUID> BEFORE_T2_RUN = new AtomicReference<>();
	private static final AtomicReference<StageGate> PREPARE_GATE = new AtomicReference<>();
	private static final AtomicReference<StartGate> START_GATE = new AtomicReference<>();
	private static final AtomicReference<Integer> STAGED_ATTEMPTS = new AtomicReference<>();

	private ConfigurableApplicationContext context;

	@AfterEach
	void closeContext() {
		MODE.set(GateMode.PASS);
		PrepareGate gate = GATE.getAndSet(null);
		if (gate != null) {
			gate.release();
		}
		StageGate beforeT2 = BEFORE_T2_GATE.getAndSet(null);
		BEFORE_T2_RUN.set(null);
		if (beforeT2 != null) {
			beforeT2.release();
		}
		StageGate prepareGate = PREPARE_GATE.getAndSet(null);
		if (prepareGate != null) {
			prepareGate.release();
		}
		StartGate startGate = START_GATE.getAndSet(null);
		if (startGate != null) {
			startGate.release();
		}
		if (context != null) {
			context.close();
		}
		STAGED_ATTEMPTS.set(null);
	}

	@AfterAll
	static void closeStub() {
		try {
			STUB.close();
		}
		finally {
			PostgresTestSupport.dropCreatedDatabases(DispatchOwnershipRaceTests.class);
		}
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

		chatService.start(account(),
				request(conversationId, runId, "Synthetic T2 committed then lost"));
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

		MODE.set(GateMode.ROLLBACK_BEFORE_COMMIT);
		UUID failedRun = UUID.randomUUID();
		UUID failedConversation = UUID.randomUUID();
		chatService.start(account(), request(failedConversation, failedRun,
				"Synthetic T2 rollback after staged write"));
		await(() -> runFailed(jdbc, failedRun), Duration.ofSeconds(5));
		assertThat(STAGED_ATTEMPTS.get()).isEqualTo(1);
		assertThat(attemptCount(jdbc, failedRun)).isZero();
		assertThat(STUB.requestCount()).isZero();

		MODE.set(GateMode.THROW_AFTER_COMMIT);
		UUID uncertainRun = UUID.randomUUID();
		UUID uncertainConversation = UUID.randomUUID();
		chatService.start(account(), request(uncertainConversation, uncertainRun,
				"Synthetic T2 uncertain commit"));
		await(() -> runFailed(jdbc, uncertainRun), Duration.ofSeconds(5));
		assertThat(attemptCount(jdbc, uncertainRun)).isEqualTo(1);
		assertThat(STUB.requestCount()).isZero();
	}

	@Test
	void actualDatabaseCommitFailureRollsBackAStagedT2AndNeverReachesHttp() throws Exception {
		String databaseUrl = PostgresTestSupport.createIsolatedDatabase("ragent_dispatch_db_commit");
		context = startWeb(databaseUrl, 8);
		JdbcClient jdbc = JdbcClient.create(dataSource(databaseUrl));
		insertAccount(jdbc);
		STUB.reset(successScenario());
		ChatService chatService = context.getBean(ChatService.class);
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		installDeferredCommitFailure(jdbc);
		Long observedCommitFailures;
		try {
			chatService.start(account(),
					request(conversationId, runId, "Synthetic database commit failure"));
			await(() -> runFailed(jdbc, runId), Duration.ofSeconds(5));
			observedCommitFailures = jdbc.sql("""
					select last_value from synthetic_commit_failure_observed
					""")
				.query(Long.class)
				.single();
		}
		finally {
			removeDeferredCommitFailure(jdbc);
		}

		assertThat(observedCommitFailures).isEqualTo(1);
		assertThat(attemptCount(jdbc, runId)).isZero();
		assertThat(jdbc.sql("select count(*) from model_attempt where grant_id is not null")
			.query(Integer.class)
			.single()).isZero();
		assertThat(STUB.requestCount()).isZero();
	}

	@Test
	void lockLossBeforeTheFinalT2PermitPreventsTheAttempt() throws Exception {
		String databaseUrl = PostgresTestSupport.createIsolatedDatabase("ragent_dispatch_t2_loss");
		context = startWeb(databaseUrl, 8);
		JdbcClient jdbc = JdbcClient.create(dataSource(databaseUrl));
		insertAccount(jdbc);
		STUB.reset(successScenario());
		ChatService chatService = context.getBean(ChatService.class);
		SingleInstanceGuard guard = context.getBean(SingleInstanceGuard.class);
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		StageGate beforeT2 = new StageGate(1);
		BEFORE_T2_RUN.set(runId);
		BEFORE_T2_GATE.set(beforeT2);

		chatService.start(account(),
				request(conversationId, runId, "Synthetic loss before final T2 permit"));
		assertThat(beforeT2.awaitEntered()).isTrue();
		terminateBackend(guard.lockBackendPid());
		await(() -> !guard.isReady(), Duration.ofSeconds(5));
		beforeT2.release();

		await(() -> runFailed(jdbc, runId), Duration.ofSeconds(5));
		assertThat(attemptCount(jdbc, runId)).isZero();
		assertThat(STUB.requestCount()).isZero();
		assertThat(jdbc.sql("select failure_code from chat_run where id = :runId")
			.param("runId", runId)
			.query(String.class)
			.single()).isEqualTo("chat_runtime_unavailable");
	}

	@Test
	void finalStartPermitWinningTheRaceMayDispatchOnceAndIsThenCancelled() throws Exception {
		String databaseUrl = PostgresTestSupport.createIsolatedDatabase("ragent_dispatch_start_race");
		context = startWeb(databaseUrl, 8);
		JdbcClient jdbc = JdbcClient.create(dataSource(databaseUrl));
		insertAccount(jdbc);
		STUB.reset(blockingStreamScenario());
		ChatService chatService = context.getBean(ChatService.class);
		SingleInstanceGuard guard = context.getBean(SingleInstanceGuard.class);
		StartGateClient modelClient = context.getBean(StartGateClient.class);
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		StartGate startGate = new StartGate();
		START_GATE.set(startGate);
		ExecutorService lossVerifier = Executors.newSingleThreadExecutor();
		try {
			chatService.start(account(),
					request(conversationId, runId, "Synthetic final start permit wins"));
			assertThat(startGate.awaitEntered()).isTrue();
			terminateBackend(guard.lockBackendPid());
			Future<?> verification = lossVerifier.submit(guard::verifyLock);
			await(() -> !guard.isReady(), Duration.ofSeconds(5));

			startGate.release();
			await(() -> !context.getBean(ChatStore.class)
				.hasActiveExecution(PostgresIntegrationTest.TEST_ACCOUNT_ID, conversationId),
					Duration.ofSeconds(10));
			verification.get(5, TimeUnit.SECONDS);
		}
		finally {
			lossVerifier.shutdownNow();
		}

		assertThat(modelClient.starts()).isEqualTo(1);
		assertThat(STUB.requestCount()).isBetween(0, 1);
		assertThat(attemptCount(jdbc, runId)).isEqualTo(1);
	}

	@Test
	void concurrentT2ContendsForTheGrantRowAndAllowsOnlyOneHttpDispatch() throws Exception {
		String databaseUrl = PostgresTestSupport.createIsolatedDatabase("ragent_dispatch_budget");
		context = startWeb(databaseUrl, 1);
		JdbcClient jdbc = JdbcClient.create(dataSource(databaseUrl));
		insertAccount(jdbc);
		UUID secondAccountId = UUID.randomUUID();
		insertAccount(jdbc, secondAccountId, "synthetic-concurrent-account");
		STUB.reset(successScenario());
		ChatService chatService = context.getBean(ChatService.class);
		UUID firstConversation = UUID.randomUUID();
		UUID secondConversation = UUID.randomUUID();
		UUID firstRun = UUID.randomUUID();
		UUID secondRun = UUID.randomUUID();
		StageGate prepareGate = new StageGate(2);
		PREPARE_GATE.set(prepareGate);
		Connection advisoryHolder = DriverManager.getConnection(databaseUrl,
				PostgresTestSupport.username(), PostgresTestSupport.password());
		try {
			advisoryHolder.setAutoCommit(true);
			try (var statement = advisoryHolder.prepareStatement("select pg_advisory_lock(?)")) {
				statement.setLong(1, GRANT_INSERT_LOCK_KEY);
				statement.execute();
			}
			installGrantContentionTrigger(jdbc);
			chatService.start(account(),
					request(firstConversation, firstRun, "Synthetic concurrent T2 first"));
			chatService.start(account(secondAccountId, "synthetic-concurrent-account"),
					request(secondConversation, secondRun, "Synthetic concurrent T2 second"));
			assertThat(prepareGate.awaitEntered()).isTrue();
			assertThat(jdbc.sql("""
					select count(*) from chat_run
					where id in (:firstRun, :secondRun) and status = 'RUNNING'
					""")
				.param("firstRun", firstRun)
				.param("secondRun", secondRun)
				.query(Integer.class)
				.single()).isEqualTo(2);

			prepareGate.release();
			await(() -> grantRowContentionObserved(jdbc), Duration.ofSeconds(10));
			advisoryHolder.close();
			await(() -> STUB.requestCount() == 1
					&& !context.getBean(ChatStore.class)
						.hasActiveExecution(PostgresIntegrationTest.TEST_ACCOUNT_ID, firstConversation)
					&& !context.getBean(ChatStore.class)
						.hasActiveExecution(secondAccountId, secondConversation),
					Duration.ofSeconds(10));
		}
		finally {
			advisoryHolder.close();
			removeGrantContentionTrigger(jdbc);
		}
		assertThat(runStatus(jdbc, firstRun)).isIn("SUCCEEDED", "FAILED");
		assertThat(runStatus(jdbc, secondRun)).isIn("SUCCEEDED", "FAILED");
		assertThat(List.of(runStatus(jdbc, firstRun), runStatus(jdbc, secondRun)))
			.containsExactlyInAnyOrder("SUCCEEDED", "FAILED");
		assertThat(jdbc.sql("""
				select failure_code from chat_run
				where status = 'FAILED' and id in (:firstRun, :secondRun)
				""")
			.param("firstRun", firstRun)
			.param("secondRun", secondRun)
			.query(String.class)
			.single()).isEqualTo("budget_exhausted");
		assertThat(STUB.requestCount()).isEqualTo(1);
		assertThat(jdbc.sql("select count(*) from model_attempt").query(Integer.class).single())
			.isEqualTo(1);
		assertThat(jdbc.sql("""
				select cost_state, actual_cost_usd
				from model_attempt
				""")
			.query((rs, row) -> new BudgetMarker(rs.getString("cost_state"),
					rs.getBigDecimal("actual_cost_usd")))
			.single()).isEqualTo(new BudgetMarker("KNOWN", new BigDecimal("0.000015000000")));
	}

	private ConfigurableApplicationContext startWeb(String databaseUrl, int maxCalls) {
		return new SpringApplicationBuilder(RagentNextApplication.class,
				DispatchTestConfiguration.class)
			.web(WebApplicationType.SERVLET)
			.run("--spring.profiles.active=dispatch-race-test",
					"--server.port=0",
					"--app.security.allowed-hosts=127.0.0.1,localhost",
					"--app.security.allowed-origins=http://127.0.0.1,http://localhost",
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
					"--app.chat.stub.max-input-tokens=32768",
					"--app.chat.stub.max-output-tokens=4096",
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
		insertAccount(jdbc, PostgresIntegrationTest.TEST_ACCOUNT_ID,
				PostgresIntegrationTest.TEST_USERNAME);
	}

	private static void insertAccount(JdbcClient jdbc, UUID accountId, String username) {
		jdbc.sql("""
				insert into account (id, username, password_hash, enabled, created_at, updated_at)
				values (:id, :username, :hash, true, :now, :now)
				on conflict (id) do nothing
				""")
			.param("id", accountId)
			.param("username", username)
			.param("hash", PostgresIntegrationTest.TEST_PASSWORD_HASH)
			.param("now", Timestamp.from(Instant.now()))
			.update();
	}

	private static AccountPrincipal account() {
		return account(PostgresIntegrationTest.TEST_ACCOUNT_ID, PostgresIntegrationTest.TEST_USERNAME);
	}

	private static AccountPrincipal account(UUID accountId, String username) {
		return new AccountPrincipal(accountId, username, PostgresIntegrationTest.TEST_PASSWORD_HASH,
				true, 0);
	}

	private static ChatRequest request(UUID conversationId, UUID runId, String message) {
		return new ChatRequest(conversationId, runId, true, message, null, "STUB", false);
	}

	private static int attemptCount(JdbcClient jdbc, UUID runId) {
		return jdbc.sql("select count(*) from model_attempt where run_id = :runId")
			.param("runId", runId)
			.query(Integer.class)
			.single();
	}

	private static String runStatus(JdbcClient jdbc, UUID runId) {
		return jdbc.sql("select status from chat_run where id = :runId")
			.param("runId", runId)
			.query(String.class)
			.single();
	}

	private static void installDeferredCommitFailure(JdbcClient jdbc) {
		jdbc.sql("create sequence synthetic_commit_failure_observed").update();
		jdbc.sql("""
				create function reject_staged_model_attempt() returns trigger language plpgsql as $$
				begin
					perform nextval('synthetic_commit_failure_observed');
					raise exception 'Synthetic database commit failure for Run %', NEW.run_id;
				end
				$$
				""").update();
		jdbc.sql("""
				create constraint trigger reject_staged_model_attempt
				after insert on model_attempt
				deferrable initially deferred
				for each row execute function reject_staged_model_attempt()
				""").update();
	}

	private static void removeDeferredCommitFailure(JdbcClient jdbc) {
		jdbc.sql("drop trigger if exists reject_staged_model_attempt on model_attempt").update();
		jdbc.sql("drop function if exists reject_staged_model_attempt()").update();
		jdbc.sql("drop sequence if exists synthetic_commit_failure_observed").update();
	}

	private static void installGrantContentionTrigger(JdbcClient jdbc) {
		jdbc.sql("""
				create function observe_model_attempt_insert() returns trigger language plpgsql as $$
				begin
					perform pg_advisory_xact_lock(%d);
					return new;
				end
				$$
				""".formatted(GRANT_INSERT_LOCK_KEY)).update();
		jdbc.sql("""
				create trigger observe_model_attempt_insert
				before insert on model_attempt
				for each row execute function observe_model_attempt_insert()
				""").update();
	}

	private static void removeGrantContentionTrigger(JdbcClient jdbc) {
		jdbc.sql("drop trigger if exists observe_model_attempt_insert on model_attempt").update();
		jdbc.sql("drop function if exists observe_model_attempt_insert()").update();
	}

	private static boolean grantRowContentionObserved(JdbcClient jdbc) {
		return Boolean.TRUE.equals(jdbc.sql("""
				select
					exists (
						select 1 from pg_stat_activity
						where datname = current_database()
							and pid <> pg_backend_pid()
							and wait_event_type = 'Lock'
							and wait_event = 'advisory'
					) as trigger_blocked,
					exists (
						select 1 from pg_stat_activity
						where datname = current_database()
							and pid <> pg_backend_pid()
							and wait_event_type = 'Lock'
							and query ilike '%from live_grant%'
							and query ilike '%for update%'
					) as grant_row_blocked
				""")
			.query((rs, row) -> rs.getBoolean("trigger_blocked") && rs.getBoolean("grant_row_blocked"))
			.single());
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

	private static DeterministicOpenAiStub.Scenario blockingStreamScenario() {
		return (exchange, request) -> {
			exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
			exchange.getResponseHeaders().set("Connection", "close");
			exchange.sendResponseHeaders(200, 0);
			try (var output = exchange.getResponseBody()) {
				DeterministicOpenAiStub.writeData(output, DeterministicOpenAiStub.roleChunk());
				while (true) {
					DeterministicOpenAiStub.writeKeepAlive(output);
					Thread.sleep(25);
				}
			}
			catch (IOException exception) {
				// Client cancellation or stub shutdown ended the streaming connection.
			}
		};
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
		ROLLBACK_BEFORE_COMMIT,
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

		@Bean
		@Primary
		ChatModelClient gatedChatModelClient(
				@Qualifier("chatModelClient") ChatModelClient delegate) {
			return new StartGateClient(delegate);
		}
	}

	static final class GatedChatStore extends JdbcChatStore {

		private final JdbcClient jdbc;
		private final PlatformTransactionManager transactionManager;

		GatedChatStore(JdbcClient jdbc, PlatformTransactionManager transactionManager,
				ChatProperties properties, Clock clock) {
			super(jdbc, transactionManager, properties, clock);
			this.jdbc = jdbc;
			this.transactionManager = transactionManager;
		}

		@Override
		public ChatStore.DispatchAttempt prepareAttempt(ChatStore.AcceptedRun acceptedRun,
				ChatModelClient.ChatModelRequest request,
				ChatModelClient.DispatchProfile dispatchProfile) {
			return prepareAttemptGated(acceptedRun,
					() -> super.prepareAttempt(acceptedRun, request, dispatchProfile));
		}

		@Override
		public ChatStore.DispatchAttempt prepareAttempt(ChatStore.AcceptedRun acceptedRun,
				ChatModelClient.PreparedRequest request,
				ChatModelClient.DispatchProfile dispatchProfile) {
			return prepareAttemptGated(acceptedRun,
					() -> super.prepareAttempt(acceptedRun, request, dispatchProfile));
		}

		private ChatStore.DispatchAttempt prepareAttemptGated(ChatStore.AcceptedRun acceptedRun,
				Supplier<ChatStore.DispatchAttempt> operation) {
			StageGate prepareGate = PREPARE_GATE.get();
			if (prepareGate != null) {
				prepareGate.enter();
			}
			if (MODE.get() == GateMode.ROLLBACK_BEFORE_COMMIT) {
				TransactionTemplate outer = new TransactionTemplate(transactionManager);
				return outer.execute(status -> {
					TransactionSynchronizationManager.registerSynchronization(
							new TransactionSynchronization() {
								@Override
								public void beforeCommit(boolean readOnly) {
									STAGED_ATTEMPTS.set(jdbc.sql("""
											select count(*) from model_attempt
											where run_id = :runId
											""")
										.param("runId", acceptedRun.runId())
										.query(Integer.class)
										.single());
									throw new IllegalStateException(
											"Synthetic rollback after staged T2");
								}
							});
					return operation.get();
				});
			}
			ChatStore.DispatchAttempt attempt = operation.get();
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

		@Override
		public boolean isRunning(ChatStore.AcceptedRun acceptedRun) {
			StageGate beforeT2 = BEFORE_T2_GATE.get();
			if (beforeT2 != null && acceptedRun.runId().equals(BEFORE_T2_RUN.get())) {
				beforeT2.enterAfterFirstCall();
			}
			return super.isRunning(acceptedRun);
		}
	}

	static final class StartGateClient implements ChatModelClient {

		private final ChatModelClient delegate;
		private final AtomicInteger starts = new AtomicInteger();

		StartGateClient(ChatModelClient delegate) {
			this.delegate = delegate;
		}

		@Override
		public ChatModelCall start(ChatModelRequest request, Duration timeout) {
			starts.incrementAndGet();
			StartGate gate = START_GATE.get();
			if (gate != null) {
				gate.enter();
			}
			return delegate.start(request, timeout);
		}

		@Override
		public ChatModelCall start(ChatModelClient.PreparedRequest request, Duration timeout) {
			starts.incrementAndGet();
			StartGate gate = START_GATE.get();
			if (gate != null) {
				gate.enter();
			}
			return delegate.start(request, timeout);
		}

		@Override
		public ChatModelClient.PreparedRequest prepare(ChatModelRequest request,
				int maxInputTokens) {
			return delegate.prepare(request, maxInputTokens);
		}

		@Override
		public DispatchProfile dispatchProfile() {
			return delegate.dispatchProfile();
		}

		@Override
		public String prepareMessage(ChatRequest request, String normalizedMessage) {
			return delegate.prepareMessage(request, normalizedMessage);
		}

		@Override
		public ChatMode mode() {
			return delegate.mode();
		}

		@Override
		public List<ChatFixture> fixtures() {
			return delegate.fixtures();
		}

		int starts() {
			return starts.get();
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

	private static final class StageGate {

		private final CountDownLatch entered;
		private final CountDownLatch released = new CountDownLatch(1);
		private final java.util.concurrent.atomic.AtomicBoolean enteredOnce =
				new java.util.concurrent.atomic.AtomicBoolean();
		private final AtomicInteger calls = new AtomicInteger();

		private StageGate(int participants) {
			this.entered = new CountDownLatch(participants);
		}

		private boolean awaitEntered() throws InterruptedException {
			return entered.await(10, TimeUnit.SECONDS);
		}

		private void enter() {
			entered.countDown();
			try {
				released.await();
			}
			catch (InterruptedException exception) {
				Thread.currentThread().interrupt();
			}
		}

		private void enterAfterFirstCall() {
			if (calls.incrementAndGet() == 2 && enteredOnce.compareAndSet(false, true)) {
				enter();
			}
		}

		private void release() {
			released.countDown();
		}
	}

	private static final class StartGate {

		private final CountDownLatch entered = new CountDownLatch(1);
		private final CountDownLatch released = new CountDownLatch(1);

		private boolean awaitEntered() throws InterruptedException {
			return entered.await(10, TimeUnit.SECONDS);
		}

		private void enter() {
			entered.countDown();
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

	private record ReservationMarker(boolean started, String providerResult,
			BigDecimal reservedCost) {
	}

	private record BudgetMarker(String costState, BigDecimal actualCost) {
	}
}
