package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.ragent.next.application.AccountChatCoordinator;
import dev.ragent.next.chat.ChatModelClient.ChatModelCall;
import dev.ragent.next.chat.ChatModelClient.ChatModelEvent;
import dev.ragent.next.chat.ChatModelClient.ChatModelRequest;
import dev.ragent.next.chat.ChatModelClient.Failed;
import dev.ragent.next.chat.ChatModelClient.FailureKind;
import dev.ragent.next.identity.AccountPrincipal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {
		"app.chat.max-concurrent=1",
		"app.chat.chunk-delay=0ms",
		"app.chat.revocation-observation-interval=50ms"
})
@AutoConfigureMockMvc
@Import(AccountRevocationLifecycleTests.BlockingConfiguration.class)
@Timeout(25)
class AccountRevocationLifecycleTests extends PostgresIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private ChatStore store;

	@Autowired
	private ConversationService conversations;

	@Autowired
	private AccountChatCoordinator accountChatCoordinator;

	@Autowired
	private PasswordEncoder passwordEncoder;

	@Autowired
	private ChatService chatService;

	@Autowired
	private BlockingModelClient modelClient;

	@BeforeEach
	void resetModelClient() {
		modelClient.reset();
	}

	@Test
	void disablingAnAccountDrivesCancellationThroughTheRunningWorker() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		MvcResult active = start(conversationId, runId);
		assertThat(modelClient.awaitEntered()).isTrue();

		assertThat(accountChatCoordinator.disable(TEST_USERNAME)).isTrue();

		assertCancelledBeforeManualRelease(conversationId, runId, active, "account_disabled");
	}

	@Test
	void resettingAPasswordDrivesCancellationThroughTheRunningWorker() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		MvcResult active = start(conversationId, runId);
		assertThat(modelClient.awaitEntered()).isTrue();

		assertThat(accountChatCoordinator.resetPassword(TEST_USERNAME,
				passwordEncoder.encode("synthetic-new-test-password"))).isTrue();

		assertThat(store.succeed(run(runId, conversationId), "Late answer")).isFalse();
		assertCancelledBeforeManualRelease(conversationId, runId, active, "credentials_reset");
	}

	@Test
	void deletingAnActiveConversationDrivesCancellationThroughTheRunningWorker() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		MvcResult active = start(conversationId, runId);
		assertThat(modelClient.awaitEntered()).isTrue();

		conversations.delete(TEST_ACCOUNT_ID, conversationId);

		assertThat(store.succeed(run(runId, conversationId), "Late answer")).isFalse();
		assertCancelledBeforeManualRelease(conversationId, runId, active, "conversation_deleted");
	}

	@Test
	void requestAuthenticatedBeforePasswordResetCannotAdmitAfterVersionChange() {
		AccountPrincipal stale = new AccountPrincipal(TEST_ACCOUNT_ID, TEST_USERNAME,
				TEST_PASSWORD_HASH, true, 0);
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();

		assertThat(accountChatCoordinator.resetPassword(TEST_USERNAME,
				passwordEncoder.encode("synthetic-new-test-password"))).isTrue();

		assertThatThrownBy(() -> chatService.start(stale,
				new ChatRequest(conversationId, runId, true, "Synthetic stale session")))
			.isInstanceOfSatisfying(ChatApiException.class, exception -> {
				assertThat(exception.status().value()).isEqualTo(401);
				assertThat(exception.code()).isEqualTo("account_revoked");
			});
		assertThat(jdbc.sql("select count(*) from chat_run where id = :runId")
			.param("runId", runId)
			.query(Integer.class)
			.single()).isZero();
		assertThat(modelClient.calls()).isZero();
	}

	private void assertCancelledBeforeManualRelease(UUID conversationId, UUID runId, MvcResult active,
			String failureCode) throws Exception {
		assertThat(store.status(TEST_ACCOUNT_ID, conversationId, runId)).contains(RunStatus.CANCELLED);
		assertThat(store.terminal(TEST_ACCOUNT_ID, conversationId, runId))
			.contains(new ChatStore.RunTerminal(RunStatus.CANCELLED, failureCode));
		assertThat(turnCount(conversationId)).isZero();
		assertThat(workerExited(runId)).isFalse();
		assertThat(store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId)).isTrue();
		assertThat(modelClient.awaitClosed()).isTrue();
		assertThat(workerExited(runId)).isFalse();
		assertThat(store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId)).isTrue();

		modelClient.allowTransportExit();
		active.getAsyncResult(10_000);
		MvcResult dispatched = mockMvc.perform(asyncDispatch(active))
			.andExpect(status().isOk())
			.andReturn();
		List<ChatTestSupport.Event> events = ChatTestSupport.events(
				dispatched.getResponse().getContentAsString(StandardCharsets.UTF_8), objectMapper);
		assertThat(events.getFirst().name()).isEqualTo("started");
		assertThat(events.getLast().name()).isEqualTo("cancelled");
		assertThat(events).extracting(ChatTestSupport.Event::name).doesNotContain("done", "error");
		assertThat(modelClient.closed()).isTrue();
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));
		assertThat(workerExited(runId)).isTrue();
		assertThat(turnCount(conversationId)).isZero();
	}

	private MvcResult start(UUID conversationId, UUID runId) throws Exception {
		return mockMvc
			.perform(ChatTestSupport.chatRequest(ChatTestSupport.nonce(mockMvc, objectMapper),
					conversationId, runId, true, "Synthetic revocation " + "x".repeat(300), objectMapper))
			.andExpect(request().asyncStarted())
			.andReturn();
	}

	private ChatStore.AcceptedRun run(UUID runId, UUID conversationId) {
		return new ChatStore.AcceptedRun(TEST_ACCOUNT_ID, conversationId, runId,
				"Synthetic revocation " + "x".repeat(300), List.of(), Instant.now(), true, 0,
				ChatStore.UNBOUND_INSTANCE_ID, false);
	}

	private int turnCount(UUID conversationId) {
		return jdbc.sql("select count(*) from chat_turn where conversation_id = :conversationId")
			.param("conversationId", conversationId)
			.query(Integer.class)
			.single();
	}

	private boolean workerExited(UUID runId) {
		return jdbc.sql("select worker_exited_at is not null from chat_run where id = :runId")
			.param("runId", runId)
			.query(Boolean.class)
			.single();
	}

	@TestConfiguration
	static class BlockingConfiguration {

		@Bean
		@Primary
		BlockingModelClient blockingModelClient() {
			return new BlockingModelClient();
		}

	}

	static final class BlockingModelClient implements ChatModelClient {

		private final List<BlockingCall> calls = new CopyOnWriteArrayList<>();

		@Override
		public ChatModelCall start(ChatModelRequest request, Duration timeout) {
			BlockingCall call = new BlockingCall();
			calls.add(call);
			return call;
		}

		boolean awaitEntered() throws InterruptedException {
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
			while (latest() == null && System.nanoTime() < deadline) {
				Thread.sleep(10);
			}
			BlockingCall latest = latest();
			return latest != null && latest.awaitEntered();
		}

		boolean closed() {
			BlockingCall latest = latest();
			return latest != null && latest.closed.get();
		}

		boolean awaitClosed() throws InterruptedException {
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
			while (!closed() && System.nanoTime() < deadline) {
				Thread.sleep(10);
			}
			return closed();
		}

		void allowTransportExit() {
			BlockingCall latest = latest();
			if (latest != null) {
				latest.allowTransportExit();
			}
		}

		int calls() {
			return calls.size();
		}

		void reset() {
			calls.forEach(call -> {
				call.close();
				call.allowTransportExit();
			});
			calls.clear();
		}

		private BlockingCall latest() {
			return calls.isEmpty() ? null : calls.getLast();
		}

	}

	private static final class BlockingCall implements ChatModelCall {

		private final CountDownLatch entered = new CountDownLatch(1);
		private final CountDownLatch release = new CountDownLatch(1);
		private final CountDownLatch transportExit = new CountDownLatch(1);
		private final AtomicBoolean closed = new AtomicBoolean();

		private boolean awaitEntered() throws InterruptedException {
			return entered.await(5, TimeUnit.SECONDS);
		}

		@Override
		public ChatModelEvent next(Duration timeout) throws InterruptedException {
			entered.countDown();
			release.await(10, TimeUnit.SECONDS);
			return new Failed(FailureKind.FAILED);
		}

		@Override
		public void awaitTransportExit() throws InterruptedException {
			transportExit.await(10, TimeUnit.SECONDS);
		}

		private void allowTransportExit() {
			transportExit.countDown();
		}

		@Override
		public void close() {
			closed.set(true);
			release.countDown();
		}

	}

}
