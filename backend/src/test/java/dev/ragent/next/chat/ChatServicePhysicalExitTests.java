package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
		"app.chat.max-concurrent=1",
		"app.chat.chunk-delay=0ms",
		"app.chat.deadline=3s"
})
@AutoConfigureMockMvc
@Import({ ChatServicePhysicalExitTests.GatedExitConfiguration.class, LegacyChatTestConfiguration.class })
@Timeout(20)
class ChatServicePhysicalExitTests extends PostgresIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private ChatStore store;

	@Autowired
	private GatedExitClient modelClient;

	@Test
	void capacityStaysOccupiedAfterDoneUntilTransportExit() throws Exception {
		UUID firstConversation = UUID.randomUUID();
		UUID firstRun = UUID.randomUUID();
		ChatTestSupport.StreamResult completed = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), firstConversation, firstRun, true,
				"Synthetic transport exit");

		assertThat(completed.body()).contains("event:done");
		assertThat(store.status(TEST_ACCOUNT_ID, firstConversation, firstRun)).contains(RunStatus.SUCCEEDED);
		assertThat(store.hasActiveExecution(TEST_ACCOUNT_ID, firstConversation)).isTrue();

		mockMvc.perform(ChatTestSupport.chatRequest(ChatTestSupport.nonce(mockMvc, objectMapper),
				UUID.randomUUID(), UUID.randomUUID(), true, "Synthetic capacity held", objectMapper))
			.andExpect(status().isTooManyRequests());

		modelClient.allowTransportExit();
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, firstConversation));

		UUID nextConversation = UUID.randomUUID();
		ChatTestSupport.StreamResult next = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), nextConversation, UUID.randomUUID(), true,
				"Synthetic after transport exit");
		assertThat(next.body()).contains("event:done");
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, nextConversation));
	}

	@TestConfiguration
	static class GatedExitConfiguration {

		@Bean
		@Primary
		GatedExitClient gatedExitClient() {
			return new GatedExitClient();
		}
	}

	static final class GatedExitClient implements ChatModelClient {

		private final AtomicBoolean blockExit = new AtomicBoolean(true);
		private final CountDownLatch exitAllowed = new CountDownLatch(1);

		@Override
		public ChatModelCall start(ChatModelRequest request, Duration timeout) {
			return new GatedCall();
		}

		private void allowTransportExit() {
			blockExit.set(false);
			exitAllowed.countDown();
		}

		private final class GatedCall implements ChatModelCall {

			private final AtomicInteger stage = new AtomicInteger();

			@Override
			public ChatModelEvent next(Duration timeout) {
				return switch (stage.getAndIncrement()) {
					case 0 -> new Text("A");
					case 1 -> new Completed(Usage.unknown());
					default -> throw new IllegalStateException("Unexpected model read");
				};
			}

			@Override
			public void awaitTransportExit() throws InterruptedException {
				if (blockExit.get()) {
					assertThat(exitAllowed.await(5, TimeUnit.SECONDS)).isTrue();
				}
			}

			@Override
			public void close() {
				// The test client reports completion through awaitTransportExit.
			}
		}
	}
}
