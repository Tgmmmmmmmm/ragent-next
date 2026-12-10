package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import dev.ragent.next.chat.ChatModelClient.ChatModelCall;
import dev.ragent.next.chat.ChatModelClient.ChatModelEvent;
import dev.ragent.next.chat.ChatModelClient.ChatModelRequest;
import dev.ragent.next.chat.ChatModelClient.Completed;
import dev.ragent.next.chat.ChatModelClient.Text;
import dev.ragent.next.chat.ChatModelClient.Usage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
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
		"app.chat.deadline=200ms",
		"app.chat.chunk-delay=0ms"
})
@AutoConfigureMockMvc
@Import({ ChatServiceDeadlineRaceTests.SlowCompletionConfiguration.class, LegacyChatTestConfiguration.class })
@Timeout(15)
class ChatServiceDeadlineRaceTests extends PostgresIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private ChatStore store;

	@Test
	void completedArrivingAfterDeadlineCannotCommitATurn() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();

		ChatTestSupport.StreamResult result = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), conversationId, runId, true,
				"Synthetic late completion");

		List<ChatTestSupport.Event> events = ChatTestSupport.events(result.body(), objectMapper);
		assertThat(events.getLast().name()).isEqualTo("error");
		assertThat(events.getLast().data().path("code").asText()).isEqualTo("deadline_exceeded");
		assertThat(events).extracting(ChatTestSupport.Event::name).doesNotContain("done");
		assertThat(store.status(TEST_ACCOUNT_ID, conversationId, runId)).contains(RunStatus.FAILED);
		assertThat(store.history(TEST_ACCOUNT_ID, conversationId))
			.hasValueSatisfying(history -> assertThat(history).isEmpty());
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));
	}

	@TestConfiguration
	static class SlowCompletionConfiguration {

		@Bean
		@Primary
		ChatModelClient slowCompletionClient() {
			return (request, timeout) -> new SlowCall();
		}
	}

	private static final class SlowCall implements ChatModelCall {

		private final AtomicInteger stage = new AtomicInteger();

		@Override
		public ChatModelEvent next(Duration timeout) throws InterruptedException {
			int current = stage.getAndIncrement();
			if (current == 0) {
				return new Text("A");
			}
			Thread.sleep(500);
			return new Completed(Usage.unknown());
		}

		@Override
		public void awaitTransportExit() {
		}

		@Override
		public void close() {
		}
	}
}
