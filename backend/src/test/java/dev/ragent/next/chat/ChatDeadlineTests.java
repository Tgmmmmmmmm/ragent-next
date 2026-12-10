package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {
		"app.chat.deadline=1ms",
		"app.chat.chunk-delay=100ms"
})
@AutoConfigureMockMvc
@Import(LegacyChatTestConfiguration.class)
class ChatDeadlineTests extends PostgresIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private ChatStore store;

	@Test
	void reportsDeadlineAsErrorWithoutCommittingATurn() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		ChatTestSupport.StreamResult result = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), conversationId, runId, true,
				"Synthetic deadline");

		List<ChatTestSupport.Event> events = ChatTestSupport.events(result.body(), objectMapper);
		assertThat(events.getFirst().name()).isEqualTo("started");
		assertThat(events.getLast().name()).isEqualTo("error");
		assertThat(events.getLast().data().path("code").asText()).isEqualTo("deadline_exceeded");
		assertThat(events).extracting(ChatTestSupport.Event::name).doesNotContain("done");
		assertThat(store.status(TEST_ACCOUNT_ID, conversationId, runId)).contains(RunStatus.FAILED);
		assertThat(store.history(TEST_ACCOUNT_ID, conversationId)).hasValueSatisfying(history -> assertThat(history).isEmpty());
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));
	}

}
