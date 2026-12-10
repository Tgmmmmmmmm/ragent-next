package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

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
@Import({ ChatFailureLifecycleTests.FailingFakeConfiguration.class, LegacyChatTestConfiguration.class })
class ChatFailureLifecycleTests extends PostgresIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private ChatStore store;

	@Test
	void failedRunCommitsNoHistoryAndTheNextTurnOnlySeesPriorSuccesses() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID firstRun = UUID.randomUUID();
		UUID failedRun = UUID.randomUUID();
		UUID finalRun = UUID.randomUUID();

		ChatTestSupport.stream(mockMvc, objectMapper, ChatTestSupport.nonce(mockMvc, objectMapper),
				conversationId, firstRun, true, "Synthetic first");
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));
		ChatTestSupport.stream(mockMvc, objectMapper, ChatTestSupport.nonce(mockMvc, objectMapper),
				conversationId, UUID.randomUUID(), false, "Synthetic second");
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));

		ChatTestSupport.StreamResult failed = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), conversationId, failedRun, false,
				"Synthetic third fails");
		List<ChatTestSupport.Event> failedEvents = ChatTestSupport.events(failed.body(), objectMapper);
		assertThat(failedEvents.getLast().name()).isEqualTo("error");
		assertThat(failedEvents).extracting(ChatTestSupport.Event::name).doesNotContain("done");
		assertThat(store.status(TEST_ACCOUNT_ID, conversationId, failedRun)).contains(RunStatus.FAILED);
		assertThat(store.history(TEST_ACCOUNT_ID, conversationId)).hasValueSatisfying(history -> assertThat(history).hasSize(2));
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));

		ChatTestSupport.StreamResult finalResult = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), conversationId, finalRun, false,
				"Synthetic fourth");
		assertThat(ChatTestSupport.streamText(ChatTestSupport.events(finalResult.body(), objectMapper)))
			.contains("history=2")
			.contains("latest=Synthetic second")
			.doesNotContain("Synthetic third fails");
		assertThat(store.status(TEST_ACCOUNT_ID, conversationId, finalRun)).contains(RunStatus.SUCCEEDED);
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));
	}

	@TestConfiguration
	static class FailingFakeConfiguration {

		@Bean
		@Primary
		DeterministicFakeResponder failingFakeResponse(ChatProperties properties) {
			return new DeterministicFakeResponder(properties) {

				private final AtomicInteger invocations = new AtomicInteger();

				@Override
				public List<String> chunks(String message, List<ChatStore.TurnRecord> history) {
					if (invocations.getAndIncrement() == 2) {
						throw new IllegalStateException("Synthetic third-turn failure");
					}
					return super.chunks(message, history);
				}

			};
		}

	}

}
