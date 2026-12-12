package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import dev.ragent.next.RagentNextApplication;
import dev.ragent.next.chat.ChatModelClient.ChatModelCall;
import dev.ragent.next.chat.ChatModelClient.ChatModelEvent;
import dev.ragent.next.chat.ChatModelClient.ChatModelRequest;
import dev.ragent.next.chat.ChatModelClient.DispatchProfile;
import dev.ragent.next.chat.ChatModelClient.Failed;
import dev.ragent.next.chat.ChatModelClient.FailureKind;
import dev.ragent.next.identity.AccountPrincipal;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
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

@Timeout(240)
class InstanceOwnershipLifecycleTests {

	private static final AtomicReference<CountDownLatch> STALLED_WORKER_EXIT =
			new AtomicReference<>();
	private static final String STARTUP_EVIDENCE = "Starting RagentNextApplication";
	private static final Duration STARTUP_REJECTION_DEADLINE =
			Duration.ofSeconds(Long.getLong(
					"ragent.test.startup-rejection-deadline-seconds", 120));
	private ConfigurableApplicationContext activeContext;
	private BlockingOpenAiServer blockingStub;

	@AfterEach
	void closeResources() {
		CountDownLatch stalledExit = STALLED_WORKER_EXIT.getAndSet(null);
		if (stalledExit != null) {
			stalledExit.countDown();
		}
		StalledExitConfiguration.workerEntered = null;
		HeldStartConfiguration.release();
		if (activeContext != null) {
			activeContext.close();
		}
		if (blockingStub != null) {
			blockingStub.close();
		}
	}

	@AfterAll
	static void dropIsolatedDatabases() {
		PostgresTestSupport.dropCreatedDatabases(InstanceOwnershipLifecycleTests.class);
	}

	@Test
	void startupLockLossCannotBecomeReadyAndPersistentOccupancyBlocksMigration() throws Exception {
		String databaseUrl = PostgresTestSupport.createIsolatedDatabase("ragent_startup_guard");
		DriverManagerDataSource dataSource = dataSource(databaseUrl);
		InstanceOccupancyStore occupancy = new InstanceOccupancyStore(dataSource);
		SingleInstanceGuard instanceA = new SingleInstanceGuard(dataSource, occupancy,
				Clock.systemUTC(), true);
		UUID instanceAId = instanceA.instanceId();
		instanceA.acquireForStartup();

		terminateBackend(instanceA.lockBackendPid());

		assertThatThrownBy(instanceA::requireStartupOwnership)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("advisory lock was lost");
		assertThatThrownBy(instanceA::markReady)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("startup is no longer active");

		JdbcClient jdbc = JdbcClient.create(dataSource);
		assertThat(jdbc.sql("select to_regclass('public.account') is null")
			.query(Boolean.class)
			.single()).isTrue();
		assertThat(jdbc.sql("select to_regclass('public.flyway_schema_history') is null")
			.query(Boolean.class)
			.single()).isTrue();
		assertThat(jdbc.sql("select instance_id from ragent_runtime.instance_occupancy where id = 1")
			.query(UUID.class)
			.single()).isEqualTo(instanceAId);

		assertBlockedStartupProcess(databaseUrl);

		assertThat(jdbc.sql("select to_regclass('public.account') is null")
			.query(Boolean.class)
			.single()).isTrue();
		assertThat(jdbc.sql("select to_regclass('public.flyway_schema_history') is null")
			.query(Boolean.class)
			.single()).isTrue();
		instanceA.close();
	}

	@Test
	void cleanShutdownWithAnActiveTransportKeepsOccupancyUntilDrainThenAllowsRestart()
			throws Exception {
		String databaseUrl = PostgresTestSupport.createIsolatedDatabase("ragent_clean_exit");
		blockingStub = BlockingOpenAiServer.start(List.of(
				DeterministicOpenAiStub.roleChunk(),
				DeterministicOpenAiStub.textChunk("Synthetic active shutdown")));
		activeContext = startWeb(databaseUrl, blockingStub.baseUrl());
		JdbcClient jdbc = JdbcClient.create(dataSource(databaseUrl));
		insertAccount(jdbc);
		ChatService chatService = activeContext.getBean(ChatService.class);
		SingleInstanceGuard guard = activeContext.getBean(SingleInstanceGuard.class);
		UUID instanceId = guard.instanceId();
		UUID conversationId = UUID.randomUUID();
		chatService.start(account(), new ChatRequest(conversationId, UUID.randomUUID(), true,
				"Synthetic active shutdown", null, "STUB", false));
		assertThat(blockingStub.awaitRequest()).isTrue();

		ExecutorService closer = Executors.newSingleThreadExecutor();
		try (Connection occupancyLock = DriverManager.getConnection(databaseUrl,
				PostgresTestSupport.username(), PostgresTestSupport.password())) {
			occupancyLock.setAutoCommit(false);
			try (var statement = occupancyLock.prepareStatement("""
					select instance_id from ragent_runtime.instance_occupancy
					where id = 1 for update
					""");
					var result = statement.executeQuery()) {
				assertThat(result.next()).isTrue();
				assertThat(result.getObject(1, UUID.class)).isEqualTo(instanceId);
			}
			Future<?> closing = closer.submit(activeContext::close);
			assertThat(blockingStub.awaitClientClosed()).isTrue();
			assertThat(currentOccupancy(jdbc)).contains(instanceId);
			assertThat(closing.isDone()).isFalse();
			occupancyLock.rollback();
			closing.get(15, TimeUnit.SECONDS);
		}
		finally {
			closer.shutdownNow();
		}
		activeContext = null;
		assertThat(currentOccupancy(jdbc)).isEmpty();

		ConfigurableApplicationContext replacement = startWeb(databaseUrl, blockingStub.baseUrl());
		try {
			assertThat(replacement.getBean(SingleInstanceGuard.class).isReady()).isTrue();
		}
		finally {
			replacement.close();
		}
		assertThat(currentOccupancy(jdbc)).isEmpty();
	}

	@Test
	void unconfirmedWorkerExitRetainsOccupancyAfterShutdownTimesOut() throws Exception {
		String databaseUrl = PostgresTestSupport.createIsolatedDatabase("ragent_stalled_exit");
		blockingStub = BlockingOpenAiServer.start(List.of(
				DeterministicOpenAiStub.roleChunk(),
				DeterministicOpenAiStub.textChunk("Synthetic stalled shutdown")));
		CountDownLatch workerEntered = new CountDownLatch(1);
		CountDownLatch workerRelease = new CountDownLatch(1);
		STALLED_WORKER_EXIT.set(workerRelease);
		StalledExitConfiguration.workerEntered = workerEntered;
		activeContext = startWeb(databaseUrl, blockingStub.baseUrl(), "250ms",
				StalledExitConfiguration.class);
		JdbcClient jdbc = JdbcClient.create(dataSource(databaseUrl));
		insertAccount(jdbc);
		UUID instanceId = activeContext.getBean(SingleInstanceGuard.class).instanceId();
		activeContext.getBean(ChatService.class)
			.start(account(), new ChatRequest(UUID.randomUUID(), UUID.randomUUID(), true,
					"Synthetic stalled shutdown", null, "STUB", false));
		assertThat(blockingStub.awaitRequest()).isTrue();

		ExecutorService closer = Executors.newSingleThreadExecutor();
		try {
			Future<?> closing = closer.submit(activeContext::close);
			assertThat(workerEntered.await(10, TimeUnit.SECONDS)).isTrue();
			closing.get(15, TimeUnit.SECONDS);
			assertThat(currentOccupancy(jdbc)).contains(instanceId);
		}
		finally {
			workerRelease.countDown();
			closer.shutdownNow();
		}
	}

	@Test
	void shutdownDeadlineBoundsHeldStartPermitAndPreservesRecoveryPath() throws Exception {
		String databaseUrl = PostgresTestSupport.createIsolatedDatabase("ragent_permit_deadline");
		CountDownLatch startEntered = new CountDownLatch(1);
		CountDownLatch releaseStart = new CountDownLatch(1);
		HeldStartConfiguration.arm(startEntered, releaseStart);
		activeContext = startWeb(databaseUrl, null, "300ms", HeldStartConfiguration.class);
		JdbcClient jdbc = JdbcClient.create(dataSource(databaseUrl));
		insertAccount(jdbc);
		SingleInstanceGuard guard = activeContext.getBean(SingleInstanceGuard.class);
		UUID instanceId = guard.instanceId();
		UUID conversationId = UUID.randomUUID();
		activeContext.getBean(ChatService.class)
			.start(account(), new ChatRequest(conversationId, UUID.randomUUID(), true,
					"Synthetic held start permit", null, "FAKE", false));
		assertThat(startEntered.await(5, TimeUnit.SECONDS)).isTrue();

		long startedAt = System.nanoTime();
		activeContext.getBean(InstanceRuntimeLifecycle.class).stop();
		long elapsed = System.nanoTime() - startedAt;
		assertThat(elapsed).isLessThan(Duration.ofSeconds(2).toNanos());
		assertThat(guard.isReady()).isFalse();
		assertThatThrownBy(guard::requireReady)
			.isInstanceOf(ChatApiException.class);
		assertThat(currentOccupancy(jdbc)).contains(instanceId);
		assertStartupRejected(databaseUrl, "already owns the database runtime lock");

		releaseStart.countDown();
		await(() -> !activeContext.getBean(ChatStore.class)
			.hasActiveExecution(PostgresIntegrationTest.TEST_ACCOUNT_ID, conversationId),
				Duration.ofSeconds(5));
		activeContext.close();
		activeContext = null;
		assertThat(currentOccupancy(jdbc)).contains(instanceId);

		runMaintenance(databaseUrl, "release-instance", instanceId.toString());
		assertThat(currentOccupancy(jdbc)).isEmpty();
		ConfigurableApplicationContext replacement = startWeb(databaseUrl, null);
		try {
			assertThat(replacement.getBean(SingleInstanceGuard.class).isReady()).isTrue();
		}
		finally {
			replacement.close();
		}
		assertThat(currentOccupancy(jdbc)).isEmpty();
	}

	@Test
	void processingKnowledgeCandidatePreservesRuntimeOwnershipUntilRecovered() {
		String databaseUrl = PostgresTestSupport.createIsolatedDatabase(
				"ragent_processing_knowledge_ownership");
		activeContext = startWeb(databaseUrl, null);
		JdbcClient jdbc = JdbcClient.create(dataSource(databaseUrl));
		insertAccount(jdbc);
		UUID knowledgeBaseId = UUID.randomUUID();
		UUID documentId = UUID.randomUUID();
		UUID versionId = UUID.randomUUID();
		insertProcessingKnowledgeCandidate(jdbc, knowledgeBaseId, documentId, versionId);
		UUID instanceId = activeContext.getBean(SingleInstanceGuard.class).instanceId();

		activeContext.close();
		activeContext = null;

		assertThat(currentOccupancy(jdbc)).contains(instanceId);
		runMaintenance(databaseUrl, "release-instance", instanceId.toString());
		assertThat(currentOccupancy(jdbc)).isEmpty();

		ConfigurableApplicationContext replacement = startWeb(databaseUrl, null);
		try {
			assertThat(jdbc.sql("""
					select status, failure_code from knowledge_document_version where id = :id
					""")
				.param("id", versionId)
				.query((rs, row) -> new KnowledgeVersionMarker(rs.getString("status"),
						rs.getString("failure_code")))
				.single())
				.isEqualTo(new KnowledgeVersionMarker("FAILED", "ingestion_interrupted"));
		}
		finally {
			replacement.close();
		}
		assertThat(currentOccupancy(jdbc)).isEmpty();
	}

	@Test
	void losingTheActiveTransportLockBlocksTakeoverUntilExactManualRelease() throws Exception {
		String databaseUrl = PostgresTestSupport.createIsolatedDatabase("ragent_active_guard");
		blockingStub = BlockingOpenAiServer.start(List.of(
				DeterministicOpenAiStub.roleChunk(),
				DeterministicOpenAiStub.textChunk("Partial response")));
		activeContext = startWeb(databaseUrl, blockingStub.baseUrl());

		JdbcClient jdbc = JdbcClient.create(dataSource(databaseUrl));
		insertAccount(jdbc);
		ChatStore store = activeContext.getBean(ChatStore.class);
		ChatModelClient modelClient = activeContext.getBean(ChatModelClient.class);
		ChatService chatService = activeContext.getBean(ChatService.class);
		SingleInstanceGuard instanceA = activeContext.getBean(SingleInstanceGuard.class);
		UUID instanceAId = instanceA.instanceId();
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();

		chatService.start(account(), new ChatRequest(conversationId, runId, true,
				"Synthetic active transport", null, "STUB", false));
		assertThat(blockingStub.awaitRequest()).isTrue();

		UUID pausedConversationId = UUID.randomUUID();
		ChatStore.AcceptedRun paused = store.accept(PostgresIntegrationTest.TEST_ACCOUNT_ID, 0,
				pausedConversationId, UUID.randomUUID(), true, "Synthetic possible dispatch",
				new ChatStore.InstanceOwnership(instanceAId, true),
				new ChatStore.ContextPolicy(modelClient.mode(),
						modelClient.dispatchProfile().systemPrompt(), 32768));
		ChatStore.DispatchAttempt pausedAttempt = store.prepareAttempt(paused,
				new ChatModelClient.ChatModelRequest("Synthetic possible dispatch", List.of()),
				modelClient.dispatchProfile());
		java.math.BigDecimal reservedCost = jdbc.sql("""
				select reserved_cost_usd from model_attempt where id = :attemptId
				""")
			.param("attemptId", pausedAttempt.id())
			.query(java.math.BigDecimal.class)
			.single();
		// The maintenance runner records the live-lock rejection without exiting in this test mode.
		runMaintenance(databaseUrl, "release-instance", instanceAId.toString());
		assertThat(currentOccupancy(jdbc)).contains(instanceAId);

		terminateBackend(instanceA.lockBackendPid());
		await(() -> !instanceA.isReady(), Duration.ofSeconds(5));
		assertThat(blockingStub.awaitClientClosed()).isTrue();
		await(() -> !store.hasActiveExecution(PostgresIntegrationTest.TEST_ACCOUNT_ID,
				conversationId), Duration.ofSeconds(5));
		assertThat(store.status(PostgresIntegrationTest.TEST_ACCOUNT_ID, pausedConversationId,
				paused.runId())).contains(RunStatus.RUNNING);

		int migrationsBeforeB = migrationCount(jdbc);
		assertBlockedStartupProcess(databaseUrl);
		assertThat(migrationCount(jdbc)).isEqualTo(migrationsBeforeB);
		assertThat(jdbc.sql("select recovered_at is null from chat_run where id = :runId")
			.param("runId", paused.runId())
			.query(Boolean.class)
			.single()).isTrue();

		activeContext.close();
		activeContext = null;
		assertThat(currentOccupancy(jdbc)).contains(instanceAId);

		runMaintenance(databaseUrl, "release-instance", UUID.randomUUID().toString());
		assertThat(currentOccupancy(jdbc)).contains(instanceAId);
		runMaintenance(databaseUrl, "release-instance", instanceAId.toString());
		assertThat(currentOccupancy(jdbc)).isEmpty();

		ConfigurableApplicationContext replacement = startWeb(databaseUrl, blockingStub.baseUrl());
		activeContext = replacement;
		assertThat(replacement.getBean(ChatStore.class)
			.status(PostgresIntegrationTest.TEST_ACCOUNT_ID, pausedConversationId,
				paused.runId())).contains(RunStatus.FAILED);
		assertThat(jdbc.sql("""
				select provider_result, reserved_cost_usd
				from model_attempt
				where id = :attemptId
				""")
			.param("attemptId", pausedAttempt.id())
			.query((rs, row) -> new AttemptMarker(rs.getString("provider_result"),
					rs.getBigDecimal("reserved_cost_usd")))
			.single()).isEqualTo(new AttemptMarker("UNKNOWN", reservedCost));
		assertThat(jdbc.sql("select count(*) from model_attempt where run_id = :runId")
			.param("runId", paused.runId())
			.query(Integer.class)
			.single()).isEqualTo(1);

		replacement.close();
		activeContext = null;
		assertThat(currentOccupancy(jdbc)).isEmpty();

		ConfigurableApplicationContext restarted = startWeb(databaseUrl, blockingStub.baseUrl());
		activeContext = restarted;
		assertThat(restarted.getBean(SingleInstanceGuard.class).isReady()).isTrue();
	}

	@Test
	void t1AndT2RejectPersistentOwnershipMismatchBeforeCreatingADispatch() throws Exception {
		String databaseUrl = PostgresTestSupport.createIsolatedDatabase("ragent_owner_fence");
		activeContext = startWeb(databaseUrl, null);
		JdbcClient jdbc = JdbcClient.create(dataSource(databaseUrl));
		insertAccount(jdbc);
		ChatStore store = activeContext.getBean(ChatStore.class);
		SingleInstanceGuard guard = activeContext.getBean(SingleInstanceGuard.class);
		UUID wrongRunId = UUID.randomUUID();

		assertThatThrownBy(() -> store.accept(PostgresIntegrationTest.TEST_ACCOUNT_ID, 0,
				UUID.randomUUID(), wrongRunId, true, "Synthetic wrong T1 owner",
				new ChatStore.InstanceOwnership(UUID.randomUUID(), true)))
			.isInstanceOfSatisfying(ChatApiException.class, exception ->
					assertThat(exception.code()).isEqualTo("instance_ownership_lost"));
		assertThat(jdbc.sql("select count(*) from chat_run where id = :runId")
			.param("runId", wrongRunId)
			.query(Integer.class)
			.single()).isZero();

		ChatStore.AcceptedRun accepted = store.accept(PostgresIntegrationTest.TEST_ACCOUNT_ID, 0,
				UUID.randomUUID(), UUID.randomUUID(), true, "Synthetic T2 owner mismatch",
				new ChatStore.InstanceOwnership(guard.instanceId(), true));
		jdbc.sql("""
				update ragent_runtime.instance_occupancy
				set instance_id = :replacement
				where id = 1
				""")
			.param("replacement", UUID.randomUUID())
			.update();
		assertThatThrownBy(() -> store.prepareAttempt(accepted,
				new ChatModelClient.ChatModelRequest("Synthetic T2 owner mismatch", List.of()),
				new ChatModelClient.DispatchProfile(ChatMode.STUB, "unused", "stub-chat",
						"deepseek-flash", "Synthetic prompt")))
			.isInstanceOfSatisfying(ChatApiException.class, exception ->
					assertThat(exception.code()).isEqualTo("instance_ownership_lost"));
		assertThat(jdbc.sql("select count(*) from model_attempt where run_id = :runId")
			.param("runId", accepted.runId())
			.query(Integer.class)
			.single()).isZero();
	}

	private ConfigurableApplicationContext startWeb(String databaseUrl, String stubUrl) {
		return startWeb(databaseUrl, stubUrl, "3s");
	}

	private ConfigurableApplicationContext startWeb(String databaseUrl, String stubUrl,
			String shutdownTimeout, Class<?>... sources) {
		String mode = stubUrl == null ? "fake" : "stub";
		String[] arguments = {
				"--spring.profiles.active=instance-ownership-test",
				"--server.port=0",
				"--spring.datasource.url=" + databaseUrl,
				"--spring.datasource.username=" + PostgresTestSupport.username(),
				"--spring.datasource.password=" + PostgresTestSupport.password(),
				"--app.chat.mode=" + mode,
				"--app.chat.chunk-delay=0ms",
				"--app.chat.deadline=5s",
				"--app.chat.revocation-observation-interval=50ms",
				"--app.runtime.instance-lock-check-interval=50ms",
				"--app.runtime.shutdown-timeout=" + shutdownTimeout,
				"--app.chat.stub.base-url=" + (stubUrl == null ? "http://127.0.0.1:1" : stubUrl),
				"--app.chat.stub.allowed-host=127.0.0.1",
				"--app.chat.stub.model=deepseek-flash",
				"--app.chat.stub.dummy-key=dummy-local-key",
				"--app.chat.stub.grant-key=instance-ownership-stub",
				"--app.chat.stub.max-calls=8",
				"--app.chat.stub.max-input-tokens=32768",
				"--app.chat.stub.max-output-tokens=4096",
				"--app.chat.stub.max-cost-usd=1.00",
				"--app.chat.stub.input-usd-per-token=0.000001",
				"--app.chat.stub.output-usd-per-token=0.000002",
				"--app.chat.stub.connect-timeout=2s",
				"--app.chat.stub.response-timeout=3s"
		};
		SpringApplicationBuilder application = new SpringApplicationBuilder(RagentNextApplication.class);
		if (sources.length > 0) {
			application.sources(sources);
		}
		return application
			.web(WebApplicationType.SERVLET)
			.run(arguments);
	}

	private void assertBlockedStartupProcess(String databaseUrl) throws Exception {
		assertStartupRejected(databaseUrl, "Previous Ragent Next instance occupancy is still active");
	}

	private void assertStartupRejected(String databaseUrl, String expectedMessage) throws Exception {
		Path java = Path.of(System.getProperty("java.home"), "bin",
				System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java");
		long startupDelayMillis = Long.getLong("ragent.test.startup-delay-millis", 0);
		if (startupDelayMillis < 0 || startupDelayMillis > 60_000) {
			throw new IllegalArgumentException(
					"ragent.test.startup-delay-millis must be between 0 and 60000");
		}
		List<String> command = new ArrayList<>();
		command.add(java.toString());
		command.add("-cp");
		command.add(System.getProperty("java.class.path"));
		if (startupDelayMillis > 0) {
			command.add(DelayedStartupLauncher.class.getName());
			command.add(Long.toString(startupDelayMillis));
		}
		else {
			command.add(RagentNextApplication.class.getName());
		}
		command.addAll(List.of(
				"--spring.profiles.active=instance-ownership-test",
				"--spring.main.banner-mode=off",
				"--server.port=0",
				"--spring.datasource.url=" + databaseUrl,
				"--spring.datasource.username=" + PostgresTestSupport.username(),
				"--spring.datasource.password=" + PostgresTestSupport.password(),
				"--app.chat.mode=fake"));
		Process process = new ProcessBuilder(command)
			.redirectErrorStream(true)
			.start();
		ChildProcessOutput output = new ChildProcessOutput(process);
		try {
			awaitStartupRejection(process, output, expectedMessage);
			String captured = output.snapshot();
			assertThat(captured)
				.as("Child process startup and rejection output")
				.contains(STARTUP_EVIDENCE)
				.contains(expectedMessage);
			assertThat(process.exitValue())
				.as("Rejected child process must exit non-zero; output:%n%s", captured)
				.isNotZero();
		}
		finally {
			if (process.isAlive()) {
				terminateProcess(process);
			}
			output.close();
		}
	}

	private void awaitStartupRejection(Process process, ChildProcessOutput output,
			String expectedMessage) throws InterruptedException {
		long startedAt = System.nanoTime();
		long deadline = startedAt + STARTUP_REJECTION_DEADLINE.toNanos();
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
			rejectionObserved |= line.contains(expectedMessage);
		}
		boolean exited = !process.isAlive();
		if (exited) {
			output.awaitComplete(Duration.ofSeconds(2));
		}
		String captured = output.snapshot();
		startupObserved |= captured.contains(STARTUP_EVIDENCE);
		rejectionObserved |= captured.contains(expectedMessage);
		Duration elapsed = Duration.ofNanos(System.nanoTime() - startedAt);
		String diagnostics = """
				childPid=%d
				phase=%s
				deadline=%s
				elapsed=%s
				startupObserved=%s
				rejectionObserved=%s
				processExited=%s
				lastLine=%s
				output:
				%s
				""".formatted(process.pid(),
				exited ? "process-exited" : rejectionObserved
						? "rejection-observed-awaiting-exit"
						: startupObserved ? "application-started-awaiting-rejection"
								: "waiting-for-application-start",
				STARTUP_REJECTION_DEADLINE, elapsed, startupObserved, rejectionObserved,
				exited, lastLine, captured);
		IOException outputFailure = output.failure();
		if (outputFailure != null) {
			throw new IllegalStateException("Test infrastructure failed while reading child output",
					outputFailure);
		}
		if (!startupObserved) {
			throw new AssertionError(
					"Child process never produced application startup evidence. " + diagnostics);
		}
		if (!rejectionObserved) {
			throw new AssertionError(
					exited
							? "Child process exited without the expected ownership rejection. "
									+ diagnostics
							: "Child process did not observe the expected ownership rejection "
									+ "before the test deadline. " + diagnostics);
		}
		if (!exited) {
			terminateProcess(process);
			throw new AssertionError(
					"Ownership rejection was observed but the child process did not exit "
							+ "before the test deadline. " + diagnostics);
		}
	}

	private static void terminateProcess(Process process) throws InterruptedException {
		process.descendants().forEach(ProcessHandle::destroyForcibly);
		process.destroyForcibly();
		if (!process.waitFor(5, TimeUnit.SECONDS)) {
			throw new IllegalStateException(
					"Unable to terminate rejected child process " + process.pid());
		}
	}

	private void runMaintenance(String databaseUrl, String command, String instanceId) {
		try (ConfigurableApplicationContext ignored = new SpringApplicationBuilder(
				RagentNextApplication.class)
			.web(WebApplicationType.NONE)
			.run("--spring.profiles.active=maintenance",
					"--spring.flyway.enabled=false",
					"--spring.datasource.url=" + databaseUrl,
					"--spring.datasource.username=" + PostgresTestSupport.username(),
					"--spring.datasource.password=" + PostgresTestSupport.password(),
					"--app.maintenance.command=" + command,
					"--app.maintenance.instance-id=" + instanceId,
					"--app.maintenance.exit-enabled=false")) {
			// Context close is the assertion boundary; the row check follows.
		}
	}

	private void terminateBackend(int pid) throws Exception {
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

	private static java.util.Optional<UUID> currentOccupancy(JdbcClient jdbc) {
		return jdbc.sql("select instance_id from ragent_runtime.instance_occupancy where id = 1")
			.query(UUID.class)
			.optional();
	}

	private static int migrationCount(JdbcClient jdbc) {
		return jdbc.sql("select count(*) from flyway_schema_history")
			.query(Integer.class)
			.single();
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

	private static void insertProcessingKnowledgeCandidate(JdbcClient jdbc, UUID knowledgeBaseId,
			UUID documentId, UUID versionId) {
		Timestamp now = Timestamp.from(Instant.now());
		jdbc.sql("""
				insert into knowledge_base (id, account_id, name, created_at, updated_at)
				values (:id, :accountId, 'Synthetic interrupted candidate', :now, :now)
				""")
			.param("id", knowledgeBaseId)
			.param("accountId", PostgresIntegrationTest.TEST_ACCOUNT_ID)
			.param("now", now)
			.update();
		jdbc.sql("""
				insert into knowledge_document
					(id, knowledge_base_id, account_id, filename, status,
						active_version_id, created_at, updated_at)
				values (:id, :knowledgeBaseId, :accountId, 'interrupted.txt', 'PROCESSING',
					null, :now, :now)
				""")
			.param("id", documentId)
			.param("knowledgeBaseId", knowledgeBaseId)
			.param("accountId", PostgresIntegrationTest.TEST_ACCOUNT_ID)
			.param("now", now)
			.update();
		byte[] content = "Synthetic interrupted candidate".getBytes(java.nio.charset.StandardCharsets.UTF_8);
		jdbc.sql("""
				insert into knowledge_document_version
					(id, document_id, version_number, content_type, byte_size,
						content_sha256, content_bytes, content_text, status, created_at, updated_at)
				values (:id, :documentId, 1, 'text/plain', :byteSize,
					repeat('b', 64), :bytes, 'Synthetic interrupted candidate',
					'PROCESSING', :now, :now)
				""")
			.param("id", versionId)
			.param("documentId", documentId)
			.param("byteSize", content.length)
			.param("bytes", content)
			.param("now", now)
			.update();
	}

	private static AccountPrincipal account() {
		return new AccountPrincipal(PostgresIntegrationTest.TEST_ACCOUNT_ID,
				PostgresIntegrationTest.TEST_USERNAME, PostgresIntegrationTest.TEST_PASSWORD_HASH,
				true, 0);
	}

	private static void await(BooleanSupplier condition, Duration timeout) throws Exception {
		long deadline = System.nanoTime() + timeout.toNanos();
		while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
			Thread.sleep(25);
		}
		assertThat(condition.getAsBoolean()).isTrue();
	}

	@TestConfiguration
	static class HeldStartConfiguration {

		private static volatile CountDownLatch startEntered;
		private static volatile CountDownLatch releaseStart;

		private static void arm(CountDownLatch entered, CountDownLatch release) {
			startEntered = entered;
			releaseStart = release;
		}

		private static void release() {
			CountDownLatch release = releaseStart;
			if (release != null) {
				release.countDown();
			}
			startEntered = null;
			releaseStart = null;
		}

		@Bean
		@Primary
		ChatModelClient heldStartClient(@Qualifier("chatModelClient") ChatModelClient delegate) {
			return new HeldStartClient(delegate);
		}
	}

	static final class HeldStartClient implements ChatModelClient {

		private final ChatModelClient delegate;

		HeldStartClient(ChatModelClient delegate) {
			this.delegate = delegate;
		}

		@Override
		public ChatModelCall start(ChatModelRequest request, Duration timeout) {
			return startAfterGate();
		}

		@Override
		public ChatModelCall start(ChatModelClient.PreparedRequest request, Duration timeout) {
			return startAfterGate();
		}

		@Override
		public ChatModelClient.PreparedRequest prepare(ChatModelRequest request,
				int maxInputTokens) {
			return delegate.prepare(request, maxInputTokens);
		}

		private ChatModelCall startAfterGate() {
			CountDownLatch entered = HeldStartConfiguration.startEntered;
			if (entered != null) {
				entered.countDown();
			}
			CountDownLatch release = HeldStartConfiguration.releaseStart;
			if (release != null) {
				boolean interrupted = false;
				while (true) {
					try {
						release.await();
						break;
					}
					catch (InterruptedException exception) {
						interrupted = true;
					}
				}
				if (interrupted) {
					Thread.currentThread().interrupt();
				}
			}
			return new ImmediateFailedCall();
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
	}

	private static final class ImmediateFailedCall implements ChatModelCall {

		@Override
		public ChatModelEvent next(Duration timeout) {
			return new Failed(FailureKind.REJECTED);
		}

		@Override
		public void awaitTransportExit() {
		}

		@Override
		public void close() {
		}
	}

	@TestConfiguration
	static class StalledExitConfiguration {

		private static volatile CountDownLatch workerEntered;

		@Bean
		@Primary
		ChatStore stalledChatStore(JdbcClient jdbc, PlatformTransactionManager transactionManager,
				ChatProperties properties, Clock clock) {
			return new StalledChatStore(jdbc, transactionManager, properties, clock);
		}
	}

	static final class StalledChatStore extends JdbcChatStore {

		StalledChatStore(JdbcClient jdbc, PlatformTransactionManager transactionManager,
				ChatProperties properties, Clock clock) {
			super(jdbc, transactionManager, properties, clock);
		}

		@Override
		public void workerExited(ChatStore.AcceptedRun acceptedRun) {
			CountDownLatch entered = StalledExitConfiguration.workerEntered;
			if (entered != null) {
				entered.countDown();
			}
			CountDownLatch release = STALLED_WORKER_EXIT.get();
			if (release != null) {
				try {
					release.await();
				}
				catch (InterruptedException exception) {
					Thread.currentThread().interrupt();
				}
			}
			super.workerExited(acceptedRun);
		}
	}

	private record AttemptMarker(String providerResult, java.math.BigDecimal reservedCost) {
	}

	private record KnowledgeVersionMarker(String status, String failureCode) {
	}

	static final class DelayedStartupLauncher {

		private DelayedStartupLauncher() {
		}

		public static void main(String[] args) throws InterruptedException {
			long delayMillis = Long.parseLong(args[0]);
			Thread.sleep(delayMillis);
			RagentNextApplication.main(Arrays.copyOfRange(args, 1, args.length));
		}
	}

}
