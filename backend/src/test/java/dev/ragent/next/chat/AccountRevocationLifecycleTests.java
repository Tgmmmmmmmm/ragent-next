package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import dev.ragent.next.identity.AccountLifecycleService;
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
		"app.chat.chunk-delay=0ms"
})
@AutoConfigureMockMvc
@Import(AccountRevocationLifecycleTests.GatedFakeConfiguration.class)
@Timeout(20)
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
	private AccountLifecycleService accountLifecycle;

	@Autowired
	private PasswordEncoder passwordEncoder;

	@Autowired
	private ChunkGate chunkGate;

	@BeforeEach
	void resetGate() {
		chunkGate.reset();
	}

	@Test
	void disablingAnAccountCancelsOpenSseAndKeepsTheWorkerSlotUntilExit() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		chunkGate.block();
		try {
			MvcResult active = start(conversationId, runId);
			assertThat(chunkGate.awaitRequested()).isTrue();

			assertThat(accountLifecycle.disable(TEST_USERNAME)).isTrue();

			assertThat(store.status(TEST_ACCOUNT_ID, conversationId, runId)).contains(RunStatus.CANCELLED);
			assertThat(store.terminal(TEST_ACCOUNT_ID, conversationId, runId))
				.contains(new ChatStore.RunTerminal(RunStatus.CANCELLED, "account_disabled"));
			assertThat(turnCount(conversationId)).isZero();
			assertThat(workerExited(runId)).isFalse();
			assertThat(store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId)).isTrue();

			chunkGate.release();
			active.getAsyncResult(5_000);
			MvcResult dispatched = mockMvc.perform(asyncDispatch(active)).andExpect(status().isOk()).andReturn();
			List<ChatTestSupport.Event> events = ChatTestSupport.events(
					dispatched.getResponse().getContentAsString(StandardCharsets.UTF_8), objectMapper);
			assertThat(events.getFirst().name()).isEqualTo("started");
			assertThat(events.getLast().name()).isEqualTo("cancelled");
			assertThat(events).extracting(ChatTestSupport.Event::name).doesNotContain("done", "error");
			ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));
			assertThat(workerExited(runId)).isTrue();
			assertThat(turnCount(conversationId)).isZero();
		}
		finally {
			chunkGate.release();
		}
	}

	@Test
	void resettingAPasswordCancelsOpenSseWithoutCommittingATurn() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		chunkGate.block();
		try {
			MvcResult active = start(conversationId, runId);
			assertThat(chunkGate.awaitRequested()).isTrue();

			assertThat(accountLifecycle.resetPassword(TEST_USERNAME,
					passwordEncoder.encode("synthetic-new-test-password"))).isTrue();

			assertThat(store.status(TEST_ACCOUNT_ID, conversationId, runId)).contains(RunStatus.CANCELLED);
			assertThat(store.terminal(TEST_ACCOUNT_ID, conversationId, runId))
				.contains(new ChatStore.RunTerminal(RunStatus.CANCELLED, "credentials_reset"));
			assertThat(store.succeed(run(runId, conversationId), "Late answer")).isFalse();
			assertThat(turnCount(conversationId)).isZero();
			assertThat(workerExited(runId)).isFalse();

			chunkGate.release();
			active.getAsyncResult(5_000);
			MvcResult dispatched = mockMvc.perform(asyncDispatch(active)).andExpect(status().isOk()).andReturn();
			assertThat(ChatTestSupport.events(
					dispatched.getResponse().getContentAsString(StandardCharsets.UTF_8), objectMapper)
				.getLast()
				.name()).isEqualTo("cancelled");
			ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));
			assertThat(workerExited(runId)).isTrue();
			assertThat(turnCount(conversationId)).isZero();
		}
		finally {
			chunkGate.release();
		}
	}

	@Test
	void deletingAnActiveConversationCancelsOpenSseAndRejectsLateSuccess() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		chunkGate.block();
		try {
			MvcResult active = start(conversationId, runId);
			assertThat(chunkGate.awaitRequested()).isTrue();

			conversations.delete(TEST_ACCOUNT_ID, conversationId);

			assertThat(store.status(TEST_ACCOUNT_ID, conversationId, runId)).contains(RunStatus.CANCELLED);
			assertThat(store.terminal(TEST_ACCOUNT_ID, conversationId, runId))
				.contains(new ChatStore.RunTerminal(RunStatus.CANCELLED, "conversation_deleted"));
			assertThat(store.succeed(run(runId, conversationId), "Late answer")).isFalse();
			assertThat(turnCount(conversationId)).isZero();
			assertThat(workerExited(runId)).isFalse();
			assertThat(store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId)).isTrue();

			chunkGate.release();
			active.getAsyncResult(5_000);
			MvcResult dispatched = mockMvc.perform(asyncDispatch(active)).andExpect(status().isOk()).andReturn();
			assertThat(ChatTestSupport.events(
					dispatched.getResponse().getContentAsString(StandardCharsets.UTF_8), objectMapper)
				.getLast()
				.name()).isEqualTo("cancelled");
			ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));
			assertThat(workerExited(runId)).isTrue();
			assertThat(turnCount(conversationId)).isZero();
		}
		finally {
			chunkGate.release();
		}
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
				"Synthetic revocation " + "x".repeat(300), List.of(), Instant.now(), true, 0);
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
	static class GatedFakeConfiguration {

		@Bean
		ChunkGate chunkGate() {
			return new ChunkGate();
		}

		@Bean
		@Primary
		DeterministicFakeResponder gatedResponder(ChatProperties properties, ChunkGate gate) {
			return new DeterministicFakeResponder(properties) {
				@Override
				public List<String> chunks(String message, List<ChatStore.TurnRecord> history) {
					gate.awaitRequestedAndRelease();
					return super.chunks(message, history);
				}
			};
		}

	}

	static final class ChunkGate {

		private volatile CountDownLatch requested = new CountDownLatch(0);
		private volatile CountDownLatch release = new CountDownLatch(0);
		private volatile boolean blocking;

		void block() {
			requested = new CountDownLatch(1);
			release = new CountDownLatch(1);
			blocking = true;
		}

		boolean awaitRequested() throws InterruptedException {
			return requested.await(2, TimeUnit.SECONDS);
		}

		void awaitRequestedAndRelease() {
			if (!blocking) {
				return;
			}
			requested.countDown();
			try {
				if (!release.await(5, TimeUnit.SECONDS)) {
					throw new IllegalStateException("Synthetic revocation gate was not released");
				}
			}
			catch (InterruptedException exception) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException("Synthetic revocation gate was interrupted", exception);
			}
		}

		void release() {
			blocking = false;
			release.countDown();
		}

		void reset() {
			release();
		}

	}

}
