package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {
		"app.chat.chunk-delay=0ms",
		"app.chat.deadline=5s"
})
@AutoConfigureMockMvc
@Import(WebClientChatServiceTests.WebClientConfiguration.class)
@org.springframework.test.context.ActiveProfiles("test")
@Timeout(20)
class WebClientChatServiceTests extends PostgresIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private ChatStore store;

	@Autowired
	private DeterministicOpenAiStub stub;

	@Autowired
	private StubModelProperties stubProperties;

	@Autowired
	private ChatProperties chatProperties;

	@Autowired
	private Clock clock;

	@BeforeEach
	void resetStub() {
		Timestamp now = Timestamp.from(clock.instant());
		jdbc.sql("""
				insert into live_grant
					(id, grant_key, environment, provider, model, data_policy, state,
						valid_from, expires_at, max_calls, max_input_tokens_per_call,
						max_output_tokens_per_call, max_cost_usd, input_usd_per_token,
						output_usd_per_token, deadline_ms, budget_scope,
						cache_hit_input_usd_per_token, cache_miss_input_usd_per_token,
						created_at, updated_at)
				values (:id, :grantKey, 'STUB_SYNTHETIC', :provider, :model, 'SYNTHETIC_ONLY',
					'ACTIVE', :validFrom, :expiresAt, 100, :maxInput, :maxOutput, :maxCost,
					:inputRate, :outputRate, :deadline, :grantKey, :inputRate, :inputRate,
					:now, :now)
				on conflict (grant_key) do update
				set state = 'ACTIVE',
					valid_from = excluded.valid_from,
					expires_at = excluded.expires_at,
					max_calls = excluded.max_calls,
					max_input_tokens_per_call = excluded.max_input_tokens_per_call,
					max_output_tokens_per_call = excluded.max_output_tokens_per_call,
					max_cost_usd = excluded.max_cost_usd,
					input_usd_per_token = excluded.input_usd_per_token,
					output_usd_per_token = excluded.output_usd_per_token,
					deadline_ms = excluded.deadline_ms,
					cache_hit_input_usd_per_token = excluded.cache_hit_input_usd_per_token,
					cache_miss_input_usd_per_token = excluded.cache_miss_input_usd_per_token,
					updated_at = excluded.updated_at
				""")
			.param("id", UUID.randomUUID())
			.param("grantKey", stubProperties.grantKey())
			.param("provider", stubProperties.allowedHost())
			.param("model", stubProperties.model())
			.param("validFrom", now)
			.param("expiresAt", Timestamp.from(clock.instant().plus(Duration.ofHours(1))))
			.param("maxInput", chatProperties.maxInputTokens())
			.param("maxOutput", chatProperties.maxOutputTokens())
			.param("maxCost", new BigDecimal("1.00"))
			.param("inputRate", stubProperties.inputUsdPerToken())
			.param("outputRate", stubProperties.outputUsdPerToken())
			.param("deadline", chatProperties.deadline().toMillis())
			.param("now", now)
			.update();
		stub.reset((exchange, request) -> DeterministicOpenAiStub.sse(exchange,
				List.of(DeterministicOpenAiStub.roleChunk(), DeterministicOpenAiStub.textChunk("Synthetic"),
						DeterministicOpenAiStub.stopChunkWithUsage(), "[DONE]")));
	}

	@Test
	void sharesTheExistingChatLifecycleAndReportsUsage() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		stub.reset((exchange, request) -> DeterministicOpenAiStub.sse(exchange,
				List.of(DeterministicOpenAiStub.roleChunk(), DeterministicOpenAiStub.textChunk("Hel"),
						DeterministicOpenAiStub.textChunk("lo"),
						DeterministicOpenAiStub.stopChunkWithUsage(), "[DONE]")));

		ChatTestSupport.StreamResult result = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), conversationId, runId, true,
				"Synthetic WebClient");

		List<ChatTestSupport.Event> events = ChatTestSupport.events(result.body(), objectMapper);
		assertThat(events.getFirst().name()).isEqualTo("started");
		assertThat(events.getLast().name()).isEqualTo("done");
		assertThat(ChatTestSupport.streamText(events)).isEqualTo("Hello");
		assertThat(events.getLast().data().path("chunks").asInt()).isEqualTo(2);
		assertThat(events.getLast().data().path("usage").path("known").asBoolean()).isTrue();
		assertThat(events.getLast().data().path("usage").path("inputTokens").asInt()).isEqualTo(11);
		assertThat(events.getLast().data().path("usage").path("outputTokens").asInt()).isEqualTo(2);
		assertThat(store.status(TEST_ACCOUNT_ID, conversationId, runId)).contains(RunStatus.SUCCEEDED);
		assertThat(store.history(TEST_ACCOUNT_ID, conversationId)).hasValueSatisfying(history -> assertThat(history)
			.containsExactly(new ChatStore.TurnRecord("Synthetic WebClient", "Hello")));
		assertThat(stub.requestCount()).isEqualTo(1);
		assertThat(jdbc.sql("""
				select actual_cost_usd
				from model_attempt where run_id = :runId
				""")
			.param("runId", runId)
			.query(BigDecimal.class)
			.single()).isEqualByComparingTo("0.000015000000");
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));
	}

	@Test
	void missingDoneFailsWithoutCommittingHistory() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		stub.reset((exchange, request) -> DeterministicOpenAiStub.sse(exchange,
				List.of(DeterministicOpenAiStub.roleChunk(), DeterministicOpenAiStub.textChunk("Partial"),
						DeterministicOpenAiStub.stopChunk())));

		ChatTestSupport.StreamResult result = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), conversationId, runId, true,
				"Synthetic missing done");

		List<ChatTestSupport.Event> events = ChatTestSupport.events(result.body(), objectMapper);
		assertThat(events.getLast().name()).isEqualTo("error");
		assertThat(events.getLast().data().path("code").asText()).isEqualTo("provider_failed");
		assertThat(events).extracting(ChatTestSupport.Event::name).doesNotContain("done");
		assertThat(store.status(TEST_ACCOUNT_ID, conversationId, runId)).contains(RunStatus.FAILED);
		assertThat(store.history(TEST_ACCOUNT_ID, conversationId))
			.hasValueSatisfying(history -> assertThat(history).isEmpty());
		assertThat(stub.requestCount()).isEqualTo(1);
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));
	}

	@Test
	void explicitRejectionAndUnknownResultUseStableDistinctCodes() throws Exception {
		UUID rejectedConversation = UUID.randomUUID();
		stub.reset((exchange, request) -> DeterministicOpenAiStub.fail(exchange, 429, "rate_limit_exceeded"));
		ChatTestSupport.StreamResult rejected = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), rejectedConversation, UUID.randomUUID(), true,
				"Synthetic rejected");
		assertThat(ChatTestSupport.events(rejected.body(), objectMapper).getLast().data().path("code").asText())
			.isEqualTo("provider_rejected");
		assertThat(stub.requestCount()).isEqualTo(1);
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, rejectedConversation));

		UUID unknownConversation = UUID.randomUUID();
		UUID unknownRun = UUID.randomUUID();
		stub.reset((exchange, request) -> DeterministicOpenAiStub.fail(exchange, 502, "bad_gateway"));
		ChatTestSupport.StreamResult unknown = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), unknownConversation, unknownRun, true,
				"Synthetic unknown");
		assertThat(ChatTestSupport.events(unknown.body(), objectMapper).getLast().data().path("code").asText())
			.isEqualTo("provider_unknown");
		assertThat(stub.requestCount()).isEqualTo(1);
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, unknownConversation));

		stub.reset((exchange, request) -> DeterministicOpenAiStub.sse(exchange,
				List.of(DeterministicOpenAiStub.roleChunk(), DeterministicOpenAiStub.textChunk("Late"),
						DeterministicOpenAiStub.stopChunk(), "[DONE]")));
		UUID continuationRun = UUID.randomUUID();
		ChatTestSupport.StreamResult continuation = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), unknownConversation, continuationRun, false,
				"Synthetic continuation");
		assertThat(ChatTestSupport.events(continuation.body(), objectMapper).getLast().name())
			.isEqualTo("done");
		assertThat(store.status(TEST_ACCOUNT_ID, unknownConversation, continuationRun))
			.contains(RunStatus.SUCCEEDED);
		assertThat(stub.requestCount()).isEqualTo(1);
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, unknownConversation));
	}

	@Test
	void downstreamChunksRemainBoundedForSmallProviderFragments() throws Exception {
		UUID conversationId = UUID.randomUUID();
		String response = "X".repeat(100);
		List<String> frames = new java.util.ArrayList<>();
		frames.add(DeterministicOpenAiStub.roleChunk());
		for (int index = 0; index < response.length(); index++) {
			frames.add(DeterministicOpenAiStub.textChunk("X"));
		}
		frames.add(DeterministicOpenAiStub.stopChunk());
		frames.add("[DONE]");
		stub.reset((exchange, request) -> DeterministicOpenAiStub.sse(exchange, frames));

		ChatTestSupport.StreamResult result = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), conversationId, UUID.randomUUID(), true,
				"Synthetic fragmenting");
		List<ChatTestSupport.Event> events = ChatTestSupport.events(result.body(), objectMapper);
		List<ChatTestSupport.Event> chunks = events.stream()
			.filter(event -> event.name().equals("chunk"))
			.toList();
		assertThat(ChatTestSupport.streamText(events)).isEqualTo(response);
		assertThat(chunks.getFirst().data().path("text").asText().codePointCount(0,
				chunks.getFirst().data().path("text").asText().length()))
			.isBetween(1, 32);
		assertThat(chunks.subList(1, chunks.size()))
			.allSatisfy(event -> assertThat(event.data().path("text").asText().codePointCount(0,
					event.data().path("text").asText().length())).isBetween(1, 32));
		assertThat(chunks).hasSize(5);
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));
	}

	@TestConfiguration
	static class WebClientConfiguration {

		@Bean(destroyMethod = "close")
		DeterministicOpenAiStub openAiStub() throws IOException {
			return DeterministicOpenAiStub.start((exchange, request) -> DeterministicOpenAiStub.fail(exchange,
					500, "not_configured"));
		}

		@Bean
		@Primary
		ChatModelClient webClientChatModelClient(DeterministicOpenAiStub stub,
				StubModelProperties stubProperties, ChatProperties chatProperties) {
			WebClientChatModelClient delegate = new WebClientChatModelClient(stub.baseUrl(),
					stubProperties.model(),
					"Synthetic system prompt.", "test-only", Duration.ofSeconds(3),
					Duration.ofSeconds(3), 512);
			return new GrantedChatModelClient(delegate, ChatMode.STUB,
					stubProperties.grantKey(), stubProperties.allowedHost(),
					stubProperties.model(), "Synthetic system prompt.", chatProperties.deadline(),
					"SYNTHETIC_ONLY");
		}
	}
}
