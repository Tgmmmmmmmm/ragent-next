package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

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
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {
		"app.chat.max-concurrent=1",
		"app.chat.chunk-delay=20ms"
})
@AutoConfigureMockMvc
@Import({ ChatCancelTests.GatedFakeConfiguration.class, LegacyChatTestConfiguration.class })
@Timeout(15)
class ChatCancelTests extends PostgresIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private ChatStore store;

	@Autowired
	private ChunkGate chunkGate;

	@BeforeEach
	void resetChunkGate() {
		chunkGate.reset();
	}

	@Test
	void cancellationWinsOnceEmitsOneTerminalEventAndReleasesWorkerCapacity() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		chunkGate.block();
		try {
			MvcResult active = mockMvc
				.perform(ChatTestSupport.chatRequest(ChatTestSupport.nonce(mockMvc, objectMapper),
						conversationId, runId, true, "Synthetic cancellation " + "x".repeat(400), objectMapper))
				.andExpect(request().asyncStarted())
				.andReturn();
			assertThat(chunkGate.awaitRequested()).isTrue();

			ChatTestSupport.CancelResult canceled = ChatTestSupport.cancel(mockMvc, objectMapper,
					ChatTestSupport.nonce(mockMvc, objectMapper), conversationId, runId);
			assertThat(canceled.data().path("conversationId").asText()).isEqualTo(conversationId.toString());
			assertThat(canceled.data().path("runId").asText()).isEqualTo(runId.toString());
			assertThat(canceled.data().path("status").asText()).isEqualTo("CANCELLED");

			ChatTestSupport.CancelResult repeated = ChatTestSupport.cancel(mockMvc, objectMapper,
					ChatTestSupport.nonce(mockMvc, objectMapper), conversationId, runId);
			assertThat(repeated.data().path("status").asText()).isEqualTo("CANCELLED");

			chunkGate.release();
			active.getAsyncResult(5_000);
			MvcResult dispatched = mockMvc.perform(asyncDispatch(active)).andExpect(status().isOk()).andReturn();
			List<ChatTestSupport.Event> events = ChatTestSupport.events(
					dispatched.getResponse().getContentAsString(StandardCharsets.UTF_8), objectMapper);
			assertThat(events.getFirst().name()).isEqualTo("started");
			assertThat(events.getLast().name()).isEqualTo("cancelled");
			assertThat(events).filteredOn(event -> event.name().equals("cancelled")).hasSize(1);
			assertThat(events).extracting(ChatTestSupport.Event::name)
				.doesNotContain("done", "error");
			assertThat(events).extracting(event -> event.data().path("sequence").asInt())
				.containsExactlyElementsOf(IntStream.rangeClosed(1, events.size()).boxed().toList());
			assertThat(store.history(TEST_ACCOUNT_ID, conversationId))
				.hasValueSatisfying(history -> assertThat(history).isEmpty());
		}
		finally {
			chunkGate.release();
		}

		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));
		ChatTestSupport.StreamResult next = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), conversationId, UUID.randomUUID(), false,
				"Synthetic after cancel");
		assertThat(ChatTestSupport.streamText(ChatTestSupport.events(next.body(), objectMapper)))
			.doesNotContain("history=");
		assertThat(store.status(TEST_ACCOUNT_ID, conversationId, runId)).contains(RunStatus.CANCELLED);
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));
	}

	@Test
	void completionFirstReturnsSucceededAndKeepsTheCommittedTurn() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		ChatTestSupport.stream(mockMvc, objectMapper, ChatTestSupport.nonce(mockMvc, objectMapper),
				conversationId, runId, true, "Synthetic completed before cancel");

		ChatTestSupport.CancelResult result = ChatTestSupport.cancel(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), conversationId, runId);

		assertThat(result.data().path("status").asText()).isEqualTo("SUCCEEDED");
		assertThat(store.history(TEST_ACCOUNT_ID, conversationId))
			.hasValueSatisfying(history -> assertThat(history).hasSize(1));
	}

	@Test
	void unknownCancellationReturns404WithoutCreatingState() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		ChatTestSupport.CsrfProof csrf = ChatTestSupport.nonce(mockMvc, objectMapper);

		MvcResult first = mockMvc
			.perform(ChatTestSupport.cancelRequest(csrf, conversationId, runId, objectMapper))
			.andExpect(status().isNotFound())
			.andReturn();
		assertThat(objectMapper.readTree(first.getResponse().getContentAsString(StandardCharsets.UTF_8))
			.path("code")
			.asText()).isEqualTo("run_not_found");
		mockMvc.perform(ChatTestSupport.cancelRequest(csrf, conversationId, runId, objectMapper))
			.andExpect(status().isNotFound());
		assertThat(store.status(TEST_ACCOUNT_ID, conversationId, runId)).isEmpty();
		assertThat(store.history(TEST_ACCOUNT_ID, conversationId)).isEmpty();
	}

	@Test
	void cancellationRequiresTheSameSecurityAndRequestShape() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		ChatTestSupport.CsrfProof csrf = ChatTestSupport.nonce(mockMvc, objectMapper);

		mockMvc.perform(post("/api/chat/cancel")
				.header(HttpHeaders.HOST, ChatTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, ChatTestSupport.ORIGIN)
				.contentType(MediaType.APPLICATION_JSON)
				.content(objectMapper.writeValueAsString(new ChatCancelRequest(conversationId, runId))))
			.andExpect(status().isForbidden());

		mockMvc.perform(post("/api/chat/cancel")
				.header(HttpHeaders.HOST, ChatTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, ChatTestSupport.ORIGIN)
				.header(ChatTestSupport.CSRF_HEADER, csrf.token())
				.cookie(csrf.cookie())
				.with(ChatTestSupport.account())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"conversationId\":\"not-a-uuid\",\"runId\":\"bad\"}"))
			.andExpect(status().isBadRequest());
	}

	@TestConfiguration
	static class GatedFakeConfiguration {

		@Bean
		ChunkGate chunkGate() {
			return new ChunkGate();
		}

		@Bean
		@Primary
		DeterministicFakeResponder gatedFakeResponse(ChatProperties properties, ChunkGate chunkGate) {
			return new DeterministicFakeResponder(properties) {
				@Override
				public List<String> chunks(String message, List<ChatStore.TurnRecord> history) {
					chunkGate.awaitRequestedAndRelease();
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
					throw new IllegalStateException("Synthetic chunk gate was not released");
				}
			}
			catch (InterruptedException exception) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException("Synthetic chunk gate was interrupted", exception);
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
