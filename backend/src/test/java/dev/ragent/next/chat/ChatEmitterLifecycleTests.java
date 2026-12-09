package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {
		"app.chat.chunk-delay=500ms"
})
@AutoConfigureMockMvc
@Timeout(15)
class ChatEmitterLifecycleTests {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private ChatStore store;

	@Test
	void emitterCompletionBeforeSuccessCancelsAndCommitsNoTurn() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		ChatTestSupport.CsrfProof csrf = ChatTestSupport.nonce(mockMvc, objectMapper);
		MvcResult result = mockMvc
			.perform(ChatTestSupport.chatRequest(csrf, conversationId, runId, true,
					"Synthetic slow disconnect " + "x".repeat(80), objectMapper))
			.andExpect(request().asyncStarted())
			.andReturn();

		result.getRequest().getAsyncContext().complete();

		ChatTestSupport.await(() -> store.status(conversationId, runId)
			.filter(status -> status == RunStatus.CANCELLED)
			.isPresent());
		ChatTestSupport.await(() -> !store.hasActiveExecution(conversationId));
		assertThat(store.history(conversationId))
			.hasValueSatisfying(history -> assertThat(history).isEmpty());
	}

	@Test
	void successBeforeEmitterCompletionRemainsCommitted() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		MvcResult result = mockMvc
			.perform(ChatTestSupport.chatRequest(ChatTestSupport.nonce(mockMvc, objectMapper),
					conversationId, runId, true, "x", objectMapper))
			.andExpect(request().asyncStarted())
			.andReturn();
		result.getAsyncResult(5_000);
		mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk());

		assertThat(store.status(conversationId, runId)).contains(RunStatus.SUCCEEDED);
		ChatTestSupport.await(() -> !store.hasActiveExecution(conversationId));
		assertThat(store.history(conversationId))
			.hasValueSatisfying(history -> assertThat(history).hasSize(1));
	}

}
