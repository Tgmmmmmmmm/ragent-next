package dev.ragent.next.chat;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {
		"app.chat.max-concurrent=1",
		"app.chat.chunk-delay=200ms"
})
@AutoConfigureMockMvc
@Import(LegacyChatTestConfiguration.class)
class ChatConcurrencyTests extends PostgresIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Test
	void rejectsAStreamBeyondTheGlobalWorkerLimit() throws Exception {
		UUID conversationId = UUID.randomUUID();
		ChatTestSupport.CsrfProof first = ChatTestSupport.nonce(mockMvc, objectMapper);
		MvcResult active = mockMvc
			.perform(ChatTestSupport.chatRequest(first, conversationId, UUID.randomUUID(), true,
					"Synthetic active stream", objectMapper))
			.andExpect(request().asyncStarted())
			.andReturn();

		ChatTestSupport.CsrfProof second = ChatTestSupport.nonce(mockMvc, objectMapper);
		mockMvc.perform(ChatTestSupport.chatRequest(second, UUID.randomUUID(), UUID.randomUUID(), true,
				"Synthetic rejected stream", objectMapper))
			.andExpect(status().isTooManyRequests());

		active.getAsyncResult(5_000);
		mockMvc.perform(asyncDispatch(active)).andExpect(status().isOk());
	}

}
