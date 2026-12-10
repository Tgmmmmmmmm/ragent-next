package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {
		"app.chat.chunk-delay=0ms"
})
@AutoConfigureMockMvc
@Import({ ChatWireBoundaryTests.MaximumFakeResponseConfiguration.class, LegacyChatTestConfiguration.class })
class ChatWireBoundaryTests extends PostgresIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private ChatStore store;

	@Test
	void keepsTheWorstLegalSuccessfulStreamWithin502EventsAnd256KiB() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		ChatTestSupport.StreamResult result = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), conversationId, runId, true,
				"Synthetic maximum");

		List<ChatTestSupport.Event> events = ChatTestSupport.events(result.body(), objectMapper);
		assertThat(events).hasSize(502);
		assertThat(events.getFirst().name()).isEqualTo("started");
		assertThat(events.getLast().name()).isEqualTo("done");
		assertThat(events.stream().filter(event -> event.name().equals("chunk"))).hasSize(500);
		assertThat(events.getLast().data().path("chunks").asInt()).isEqualTo(500);
		assertThat(result.bytes().length).isLessThanOrEqualTo(256 * 1024);
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));
	}

	@TestConfiguration
	static class MaximumFakeResponseConfiguration {

		@Bean
		@Primary
		DeterministicFakeResponder maximumFakeResponse(ChatProperties properties) {
			return new DeterministicFakeResponder(properties) {
				@Override
				public List<String> chunks(String message, List<ChatStore.TurnRecord> history) {
					String response = "\u0001".repeat(16000);
					List<String> chunks = new ArrayList<>();
					for (int start = 0; start < response.length(); start += 32) {
						chunks.add(response.substring(start, Math.min(start + 32, response.length())));
					}
					return chunks;
				}
			};
		}

	}

}
