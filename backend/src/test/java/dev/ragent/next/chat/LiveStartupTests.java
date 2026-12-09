package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import dev.ragent.next.chat.ChatModelClient.ChatModelCall;
import dev.ragent.next.chat.ChatModelClient.ChatModelEvent;
import dev.ragent.next.chat.ChatModelClient.Completed;
import dev.ragent.next.chat.ChatModelClient.Failed;
import dev.ragent.next.chat.ChatModelClient.FailureKind;
import dev.ragent.next.chat.ChatModelClient.Text;
import dev.ragent.next.chat.ChatModelClient.Usage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {
		"app.chat.mode=live",
		"app.chat.deadline=30s",
		"app.chat.emission-timeout=35s",
		"app.chat.ui.stream-timeout=40s",
		"app.chat.max-concurrent=1",
		"app.chat.chunk-delay=0ms"
})
@AutoConfigureMockMvc
@Import(LiveStartupTests.LocalStandInConfiguration.class)
class LiveStartupTests {

	private static final Path TEMP_DIRECTORY = createTempDirectory();
	private static final Path GRANT_FILE = write("live-grant.json", grant());
	private static final Path KEY_FILE = write("provider-api-key", "synthetic-local-key");
	private static final LocalStandIn LOCAL_STAND_IN = new LocalStandIn();

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private ChatStore store;

	@BeforeEach
	void resetStandIn() {
		LOCAL_STAND_IN.reset();
	}

	@Test
	void startsLiveModeWithSyntheticGrantAndLocalStandInWithoutCallingAProvider() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();

		ChatTestSupport.StreamResult result = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), conversationId, runId, true,
				"Synthetic fixture label", "project-summary");

		assertThat(ChatTestSupport.streamText(ChatTestSupport.events(result.body(), objectMapper)))
			.isEqualTo("Local stand-in output");
		assertThat(store.status(conversationId, runId)).contains(RunStatus.SUCCEEDED);
		assertThat(LOCAL_STAND_IN.calls()).isEqualTo(1);
		ChatTestSupport.await(() -> !store.hasActiveExecution(conversationId));
	}

	@Test
	void rejectsARequestForAFixtureOutsideTheRuntimeGrant() throws Exception {
		MvcResult result = mockMvc
			.perform(ChatTestSupport.chatRequest("/api/chat", ChatTestSupport.nonce(mockMvc, objectMapper),
					new ChatRequest(UUID.randomUUID(), UUID.randomUUID(), true, "Synthetic fixture label",
							"synthetic-follow-up"),
					objectMapper))
			.andExpect(status().isBadRequest())
			.andReturn();

		assertThat(objectMapper.readTree(result.getResponse().getContentAsString()).path("code").asText())
			.isEqualTo("invalid_fixture");
		assertThat(LOCAL_STAND_IN.calls()).isZero();
	}

	@DynamicPropertySource
	static void liveProperties(DynamicPropertyRegistry registry) {
		registry.add("app.chat.live.grant-file", GRANT_FILE::toString);
		registry.add("app.chat.live.api-key-file", KEY_FILE::toString);
	}

	@AfterAll
	static void cleanUpSyntheticSecrets() throws IOException {
		Files.deleteIfExists(KEY_FILE);
		Files.deleteIfExists(GRANT_FILE);
		Files.deleteIfExists(TEMP_DIRECTORY);
	}

	private static Path createTempDirectory() {
		try {
			return Files.createTempDirectory("ragent-live-startup-");
		}
		catch (IOException exception) {
			throw new ExceptionInInitializerError(exception);
		}
	}

	private static Path write(String name, String value) {
		try {
			return Files.writeString(TEMP_DIRECTORY.resolve(name), value, StandardCharsets.UTF_8);
		}
		catch (IOException exception) {
			throw new ExceptionInInitializerError(exception);
		}
	}

	private static String grant() {
		return """
				{
				  "baseUrl": "https://api.deepseek.com",
				  "allowedHost": "api.deepseek.com",
				  "model": "deepseek-flash",
				  "allowedFixtures": ["project-summary"],
				  "deadline": "PT30S",
				  "expiresAt": "%s",
				  "maxCalls": 1,
				  "maxInputTokens": 4096,
				  "maxOutputTokens": 512,
				  "maxCostUsd": 0.10,
				  "inputUsdPerToken": 0.0000003,
				  "outputUsdPerToken": 0.0000012,
				  "connectTimeout": "PT5S",
				  "responseTimeout": "PT10S"
				}
				""".formatted(Instant.now().plus(Duration.ofMinutes(10)));
	}

	@TestConfiguration
	static class LocalStandInConfiguration {

		@Bean
		@Primary
		ChatModelClient localLiveChatModelClient(Clock clock) {
			LiveGrantLoader.LiveModelSettings settings = new LiveGrantLoader().load(GRANT_FILE.toString(),
					KEY_FILE.toString(), clock, Duration.ofSeconds(30));
			return new BudgetedChatModelClient(LOCAL_STAND_IN,
					new ChatCallBudget(settings.budgetPolicy(), "Synthetic system prompt.", clock),
					ChatMode.LIVE, settings.allowedFixtures());
		}

	}

	private static final class LocalStandIn implements ChatModelClient {

		private final AtomicInteger calls = new AtomicInteger();

		@Override
		public ChatModelCall start(ChatModelRequest request, Duration timeout) {
			calls.incrementAndGet();
			return new LocalCall();
		}

		private int calls() {
			return calls.get();
		}

		private void reset() {
			calls.set(0);
		}

	}

	private static final class LocalCall implements ChatModelCall {

		private final AtomicBoolean completed = new AtomicBoolean();
		private final AtomicBoolean closed = new AtomicBoolean();

		@Override
		public ChatModelEvent next(Duration timeout) {
			if (closed.get()) {
				return new Failed(FailureKind.FAILED);
			}
			if (completed.compareAndSet(false, true)) {
				return new Text("Local stand-in output");
			}
			return new Completed(Usage.unknown());
		}

		@Override
		public void awaitTransportExit() {
		}

		@Override
		public void close() {
			closed.set(true);
		}

	}

}
