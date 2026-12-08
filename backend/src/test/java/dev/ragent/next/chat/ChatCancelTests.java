package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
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
class ChatCancelTests {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private ChatStore store;

	@Test
	void cancellationWinsOnceEmitsOneTerminalEventAndReleasesWorkerCapacity() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		MvcResult active = mockMvc
			.perform(ChatTestSupport.chatRequest(ChatTestSupport.nonce(mockMvc, objectMapper),
					conversationId, runId, true, "Synthetic cancellation " + "x".repeat(400), objectMapper))
			.andExpect(request().asyncStarted())
			.andReturn();

		ChatTestSupport.CancelResult canceled = ChatTestSupport.cancel(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), conversationId, runId);
		assertThat(canceled.data().path("conversationId").asText()).isEqualTo(conversationId.toString());
		assertThat(canceled.data().path("runId").asText()).isEqualTo(runId.toString());
		assertThat(canceled.data().path("status").asText()).isEqualTo("CANCELLED");

		ChatTestSupport.CancelResult repeated = ChatTestSupport.cancel(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), conversationId, runId);
		assertThat(repeated.data().path("status").asText()).isEqualTo("CANCELLED");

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
		assertThat(store.history(conversationId))
			.hasValueSatisfying(history -> assertThat(history).isEmpty());

		ChatTestSupport.await(() -> !store.hasActiveExecution(conversationId));
		ChatTestSupport.StreamResult next = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), conversationId, UUID.randomUUID(), false,
				"Synthetic after cancel");
		assertThat(ChatTestSupport.streamText(ChatTestSupport.events(next.body(), objectMapper)))
			.doesNotContain("history=");
		assertThat(store.status(conversationId, runId)).contains(RunStatus.CANCELLED);
		ChatTestSupport.await(() -> !store.hasActiveExecution(conversationId));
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
		assertThat(store.history(conversationId))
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
		assertThat(store.status(conversationId, runId)).isEmpty();
		assertThat(store.history(conversationId)).isEmpty();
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
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"conversationId\":\"not-a-uuid\",\"runId\":\"bad\"}"))
			.andExpect(status().isBadRequest());
	}

}
