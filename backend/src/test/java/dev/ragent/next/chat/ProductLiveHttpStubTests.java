package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.math.BigDecimal;
import java.sql.Timestamp;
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
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = "app.chat.deadline=5s")
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(ProductLiveHttpStubTests.ProductStubConfiguration.class)
@Timeout(20)
class ProductLiveHttpStubTests extends PostgresIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private ChatStore store;

	@Autowired
	private ChatProperties properties;

	@Autowired
	private ProductGrantMaintenanceService maintenance;

	@Autowired
	private DeterministicOpenAiStub stub;

	@BeforeEach
	void resetProductState() {
		jdbc.sql("""
				update product_budget_guard
				set state = 'NORMAL', state_reason = null, review_note = null,
					reviewed_at = null, updated_at = now()
				where id = 1
				""").update();
		jdbc.sql("delete from live_grant").update();
		Timestamp now = Timestamp.from(java.time.Instant.now());
		jdbc.sql("""
				insert into live_grant
					(id, grant_key, environment, provider, model, data_policy, state,
						valid_from, expires_at, max_calls, max_input_tokens_per_call,
						max_output_tokens_per_call, max_cost_usd, input_usd_per_token,
						output_usd_per_token, deadline_ms, budget_scope, rate_source,
						rate_verified_on, cache_hit_input_usd_per_token,
						cache_miss_input_usd_per_token, created_at, updated_at)
				values (:id, :grantKey, 'PRODUCT', :provider, :model, :dataPolicy, 'ACTIVE',
					:validFrom, :expiresAt, 10, :maxInput, :maxOutput, 1.00,
					:cacheMiss, :output, :deadline, :scope, :rateSource, CURRENT_DATE,
					:cacheHit, :cacheMiss, :now, :now)
				""")
			.param("id", UUID.randomUUID())
			.param("grantKey", ProductLiveContract.MODEL + "-stub")
			.param("provider", ProductLiveContract.PROVIDER_HOST)
			.param("model", ProductLiveContract.MODEL)
			.param("dataPolicy", ProductLiveContract.DATA_POLICY)
			.param("validFrom", Timestamp.from(java.time.Instant.now().minusSeconds(10)))
			.param("expiresAt", Timestamp.from(java.time.Instant.now().plusSeconds(3600)))
			.param("maxInput", properties.maxInputTokens())
			.param("maxOutput", properties.maxOutputTokens())
			.param("cacheHit", ProductLiveContract.PEAK_CACHE_HIT_INPUT_USD_PER_TOKEN)
			.param("cacheMiss", ProductLiveContract.PEAK_CACHE_MISS_INPUT_USD_PER_TOKEN)
			.param("output", ProductLiveContract.PEAK_OUTPUT_USD_PER_TOKEN)
			.param("deadline", properties.deadline().toMillis())
			.param("scope", ProductLiveContract.PRODUCT_BUDGET_SCOPE)
			.param("rateSource", ProductLiveContract.RATE_SOURCE)
			.param("now", now)
			.update();
		stub.reset((exchange, request) -> DeterministicOpenAiStub.sse(exchange, List.of(
				DeterministicOpenAiStub.roleChunk(),
				DeterministicOpenAiStub.textChunk("Synthetic product"),
				DeterministicOpenAiStub.stopChunkWithUsage(), "[DONE]")));
	}

	@Test
	void liveDispatchRequiresAConfirmationBoundToTheCurrentMode() throws Exception {
		ChatTestSupport.CsrfProof csrf = ChatTestSupport.nonce(mockMvc, objectMapper);
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		ChatRequest unconfirmed = new ChatRequest(conversationId, runId, true,
				"Synthetic unconfirmed Live request", null, "LIVE", false);
		mockMvc.perform(ChatTestSupport.chatRequest("/api/chat", csrf, unconfirmed, objectMapper))
			.andExpect(status().isBadRequest());
		assertThat(count("select count(*) from chat_run")).isZero();
		assertThat(count("select count(*) from model_attempt")).isZero();
		assertThat(stub.requestCount()).isZero();

		ChatRequest mismatched = new ChatRequest(UUID.randomUUID(), UUID.randomUUID(), true,
				"Synthetic mismatched mode", null, "FAKE", false);
		mockMvc.perform(ChatTestSupport.chatRequest("/api/chat", csrf, mismatched, objectMapper))
			.andExpect(status().isBadRequest());
		assertThat(count("select count(*) from chat_run")).isZero();
		assertThat(count("select count(*) from model_attempt")).isZero();
		assertThat(stub.requestCount()).isZero();
	}

	@Test
	void externalProviderConfirmationRequiresAPlainJsonBooleanBeforeAdmission()
			throws Exception {
		ChatTestSupport.CsrfProof csrf = ChatTestSupport.nonce(mockMvc, objectMapper);
		List<String> invalidValues = List.of(
				"\"true\"", "\"false\"", "1", "0", "{}", "[]", "null");
		for (String invalid : invalidValues) {
			int runsBefore = count("select count(*) from chat_run");
			int attemptsBefore = count("select count(*) from model_attempt");
			mockMvc.perform(rawLiveRequest(csrf, UUID.randomUUID(), UUID.randomUUID(), invalid))
				.andExpect(status().isBadRequest())
				.andExpect(content().string(containsString("invalid_request")));
			assertThat(count("select count(*) from chat_run")).isEqualTo(runsBefore);
			assertThat(count("select count(*) from model_attempt")).isEqualTo(attemptsBefore);
			assertThat(stub.requestCount()).isZero();
		}

		int runsBefore = count("select count(*) from chat_run");
		mockMvc.perform(rawLiveRequest(csrf, UUID.randomUUID(), UUID.randomUUID(), null))
			.andExpect(status().isBadRequest())
			.andExpect(content().string(containsString("invalid_request")));
		assertThat(count("select count(*) from chat_run")).isEqualTo(runsBefore);
		assertThat(stub.requestCount()).isZero();

		mockMvc.perform(rawLiveRequest(csrf, UUID.randomUUID(), UUID.randomUUID(), "false"))
			.andExpect(status().isBadRequest())
			.andExpect(content().string(
					containsString("external_provider_confirmation_required")));
		assertThat(count("select count(*) from chat_run")).isEqualTo(runsBefore);
		assertThat(stub.requestCount()).isZero();

		MvcResult pending = mockMvc
			.perform(rawLiveRequest(csrf, UUID.randomUUID(), UUID.randomUUID(), "true"))
			.andExpect(request().asyncStarted())
			.andReturn();
		pending.getAsyncResult(5_000);
		MvcResult completed = mockMvc.perform(asyncDispatch(pending))
			.andExpect(status().isOk())
			.andReturn();
		assertThat(completed.getResponse().getContentAsString())
			.contains("event:done");
		assertThat(stub.requestCount()).isEqualTo(1);
	}

	@Test
	void confirmedLiveRequestUsesTheDurableAttemptAndExactRateSnapshot() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		ChatTestSupport.StreamResult result = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), conversationId, runId, true,
				"Synthetic confirmed Live");

		List<ChatTestSupport.Event> events = ChatTestSupport.events(result.body(), objectMapper);
		assertThat(events.getLast().name()).isEqualTo("done");
		assertThat(stub.requestCount()).isEqualTo(1);
		assertThat(jdbc.sql("""
				select actual_cost_usd, input_tokens, output_tokens, cached_input_tokens
				from model_attempt where run_id = :runId
				""")
			.param("runId", runId)
			.query((rs, row) -> new Settlement(rs.getBigDecimal("actual_cost_usd"),
					rs.getLong("input_tokens"), rs.getInt("output_tokens"),
					rs.getInt("cached_input_tokens")))
			.single())
			.isEqualTo(new Settlement(new BigDecimal("0.000004818000"), 11, 2, 3));
	}

	@Test
	void malformedProviderUsageFreezesTheGlobalProductDomainBeforeAnotherDispatch() throws Exception {
		String malformed = "{\"id\":\"chatcmpl-stub\",\"object\":\"chat.completion.chunk\","
				+ "\"created\":1,\"model\":\"deepseek-flash\",\"choices\":[],"
				+ "\"usage\":{\"prompt_tokens\":\"bad\",\"completion_tokens\":2}}";
		stub.reset((exchange, request) -> DeterministicOpenAiStub.sse(exchange, List.of(
				DeterministicOpenAiStub.roleChunk(),
				DeterministicOpenAiStub.textChunk("Synthetic anomaly"),
				DeterministicOpenAiStub.stopChunk(), malformed, "[DONE]")));
		UUID firstConversation = UUID.randomUUID();
		UUID firstRun = UUID.randomUUID();
		ChatTestSupport.StreamResult failed = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), firstConversation, firstRun, true,
				"Synthetic malformed usage");
		assertThat(ChatTestSupport.events(failed.body(), objectMapper).getLast().data()
			.path("code").asText()).isEqualTo("provider_usage_anomaly");
		assertThat(jdbc.sql("""
				select provider_failure_code, anomaly_state
				from model_attempt where run_id = :runId
				""")
			.param("runId", firstRun)
			.query((rs, row) -> new Anomaly(rs.getString("provider_failure_code"),
					rs.getString("anomaly_state")))
			.single()).isEqualTo(new Anomaly("provider_usage_anomaly", "UNRESOLVED"));
		assertThat(jdbc.sql("select state from product_budget_guard where id = 1")
			.query(String.class).single()).isEqualTo("FROZEN");

		int attemptsBefore = count("select count(*) from model_attempt");
		ChatTestSupport.StreamResult rejected = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), UUID.randomUUID(), UUID.randomUUID(),
				true, "Synthetic blocked after anomaly");
		assertThat(ChatTestSupport.events(rejected.body(), objectMapper).getLast().data()
			.path("code").asText()).isEqualTo("product_budget_frozen");
		assertThat(count("select count(*) from model_attempt")).isEqualTo(attemptsBefore);
		assertThat(stub.requestCount()).isEqualTo(1);
	}

	@Test
	void invalidChoicesCannotDowngradeInvalidProviderUsageOrBypassGlobalFreeze() throws Exception {
		stub.reset((exchange, request) -> DeterministicOpenAiStub.sse(exchange, List.of(
				DeterministicOpenAiStub.roleChunk(),
				DeterministicOpenAiStub.textChunk("Synthetic conflicting anomaly"),
				DeterministicOpenAiStub.stopChunk(),
				chunkWith("\"invalid\"",
						"{\"prompt_tokens\":\"bad\",\"completion_tokens\":2}"),
				"[DONE]")));
		UUID runId = UUID.randomUUID();
		ChatTestSupport.StreamResult result = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), UUID.randomUUID(), runId, true,
				"Synthetic conflicting malformed usage");

		assertThat(ChatTestSupport.events(result.body(), objectMapper).getLast().data()
			.path("code").asText()).isEqualTo("provider_usage_anomaly");
		UUID attemptId = jdbc.sql("select id from model_attempt where run_id = :runId")
			.param("runId", runId)
			.query(UUID.class)
			.single();
		assertThat(jdbc.sql("""
				select provider_result, provider_failure_code, usage_state, cost_state,
					actual_cost_usd, reserved_cost_usd, anomaly_state,
					settled_at is not null as settled
				from model_attempt where id = :attemptId
				""")
			.param("attemptId", attemptId)
			.query((rs, row) -> new UsageAnomalyAttempt(rs.getString("provider_result"),
					rs.getString("provider_failure_code"), rs.getString("usage_state"),
					rs.getString("cost_state"), rs.getBigDecimal("actual_cost_usd"),
					rs.getBigDecimal("reserved_cost_usd"), rs.getString("anomaly_state"),
					rs.getBoolean("settled")))
			.single())
			.satisfies(row -> {
				assertThat(row.providerResult()).isEqualTo("USAGE_ANOMALY");
				assertThat(row.failureCode()).isEqualTo("provider_usage_anomaly");
				assertThat(row.usageState()).isEqualTo("UNKNOWN");
				assertThat(row.costState()).isEqualTo("UNKNOWN");
				assertThat(row.actualCost()).isNull();
				assertThat(row.reservedCost()).isPositive();
				assertThat(row.anomalyState()).isEqualTo("UNRESOLVED");
				assertThat(row.settled()).isTrue();
			});
		assertThat(jdbc.sql("select state from product_budget_guard where id = 1")
			.query(String.class).single()).isEqualTo("FROZEN");
		assertThat(jdbc.sql("""
				select state from live_grant
				where grant_key = :grantKey
				""")
			.param("grantKey", ProductLiveContract.MODEL + "-stub")
			.query(String.class).single()).isEqualTo("FROZEN");

		int attemptsBefore = count("select count(*) from model_attempt");
		ChatTestSupport.StreamResult rejected = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), UUID.randomUUID(), UUID.randomUUID(),
				true, "Synthetic blocked after conflicting anomaly");
		assertThat(ChatTestSupport.events(rejected.body(), objectMapper).getLast().data()
			.path("code").asText()).isEqualTo("product_budget_frozen");
		assertThat(count("select count(*) from model_attempt")).isEqualTo(attemptsBefore);
		assertThat(stub.requestCount()).isEqualTo(1);
		assertThat(jdbc.sql("select id from model_attempt where id = :attemptId")
			.param("attemptId", attemptId)
			.query(UUID.class)
			.single()).isEqualTo(attemptId);
	}

	@Test
	void validUsageWithInvalidChoicesRemainsFailedWithoutFreezingProduct() throws Exception {
		stub.reset((exchange, request) -> DeterministicOpenAiStub.sse(exchange, List.of(
				DeterministicOpenAiStub.roleChunk(),
				DeterministicOpenAiStub.textChunk("Synthetic ordinary protocol failure"),
				DeterministicOpenAiStub.stopChunk(),
				chunkWith("\"invalid\"",
						"{\"prompt_tokens\":11,\"completion_tokens\":2,"
								+ "\"total_tokens\":13,\"prompt_cache_hit_tokens\":3,"
								+ "\"prompt_cache_miss_tokens\":8}"),
				"[DONE]")));
		UUID runId = UUID.randomUUID();
		ChatTestSupport.StreamResult result = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), UUID.randomUUID(), runId, true,
				"Synthetic valid usage invalid choices");

		assertThat(ChatTestSupport.events(result.body(), objectMapper).getLast().data()
			.path("code").asText()).isEqualTo("provider_failed");
		assertThat(jdbc.sql("""
				select provider_result, provider_failure_code, usage_state, cost_state,
					anomaly_state
				from model_attempt where run_id = :runId
				""")
			.param("runId", runId)
			.query((rs, row) -> new OrdinaryFailure(rs.getString("provider_result"),
					rs.getString("provider_failure_code"), rs.getString("usage_state"),
					rs.getString("cost_state"), rs.getString("anomaly_state")))
			.single()).isEqualTo(new OrdinaryFailure("FAILED", "provider_failed", "UNKNOWN",
					"UNKNOWN", "NONE"));
		assertThat(jdbc.sql("select state from product_budget_guard where id = 1")
			.query(String.class).single()).isEqualTo("NORMAL");
		assertThat(jdbc.sql("""
				select state from live_grant
				where grant_key = :grantKey
				""")
			.param("grantKey", ProductLiveContract.MODEL + "-stub")
			.query(String.class).single()).isEqualTo("ACTIVE");
	}

	@Test
	void revokedGrantCannotBeFrozenOrResumedAndNeverReachesProvider() throws Exception {
		String grantKey = ProductLiveContract.MODEL + "-stub";
		maintenance.changeState(grantKey, "REVOKED",
				"Synthetic terminal revocation end-to-end.");
		assertThatThrownBy(() -> maintenance.changeState(grantKey, "FROZEN",
				"Synthetic forbidden freeze."))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("terminal");
		assertThatThrownBy(() -> maintenance.resume(grantKey,
				"Synthetic forbidden resume."))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("revoked");
		assertThat(jdbc.sql("""
				select state, revoked_at is not null
				from live_grant where grant_key = :grantKey
				""")
			.param("grantKey", grantKey)
			.query((rs, row) -> new GrantState(rs.getString("state"),
					rs.getBoolean(2)))
			.single()).isEqualTo(new GrantState("REVOKED", true));

		UUID runId = UUID.randomUUID();
		ChatTestSupport.StreamResult result = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), UUID.randomUUID(), runId, true,
				"Synthetic blocked by terminal grant");
		assertThat(ChatTestSupport.events(result.body(), objectMapper).getLast().data()
			.path("code").asText()).isEqualTo("grant_revoked");
		assertThat(jdbc.sql("select count(*) from model_attempt where run_id = :runId")
			.param("runId", runId)
			.query(Integer.class)
			.single()).isZero();
		assertThat(stub.requestCount()).isZero();
	}

	@Test
	void validUsageBeyondTheReservationIsRecordedAndFreezesTheProductDomain() throws Exception {
		stub.reset((exchange, request) -> DeterministicOpenAiStub.sse(exchange, List.of(
				DeterministicOpenAiStub.roleChunk(),
				DeterministicOpenAiStub.textChunk("Synthetic over reservation"),
				DeterministicOpenAiStub.stopChunk(),
				usageFrame(11, 5000, 3, 8),
				"[DONE]")));
		UUID runId = UUID.randomUUID();
		ChatTestSupport.StreamResult result = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), UUID.randomUUID(), runId, true,
				"Synthetic over-reservation usage");

		assertThat(ChatTestSupport.events(result.body(), objectMapper).getLast().data()
			.path("code").asText()).isEqualTo("budget_anomaly");
		assertThat(jdbc.sql("""
				select usage_state, cost_state, actual_cost_usd, reserved_cost_usd, anomaly_state
				from model_attempt where run_id = :runId
				""")
			.param("runId", runId)
			.query((rs, row) -> new OverReservation(rs.getString("usage_state"),
					rs.getString("cost_state"), rs.getBigDecimal("actual_cost_usd"),
					rs.getBigDecimal("reserved_cost_usd"), rs.getString("anomaly_state")))
			.single())
			.satisfies(row -> {
				assertThat(row.usageState()).isEqualTo("KNOWN");
				assertThat(row.costState()).isEqualTo("KNOWN");
				assertThat(row.actualCost()).isGreaterThan(row.reservedCost());
				assertThat(row.anomalyState()).isEqualTo("UNRESOLVED");
			});
		assertThat(jdbc.sql("select state from product_budget_guard where id = 1")
			.query(String.class).single()).isEqualTo("FROZEN");
		assertThat(stub.requestCount()).isEqualTo(1);
	}

	@Test
	void absentUsageRemainsOrdinaryUnknownWithoutFreezingTheProductDomain() throws Exception {
		stub.reset((exchange, request) -> DeterministicOpenAiStub.sse(exchange, List.of(
				DeterministicOpenAiStub.roleChunk(),
				DeterministicOpenAiStub.textChunk("Synthetic unknown usage"),
				DeterministicOpenAiStub.stopChunk(),
				"[DONE]")));
		UUID runId = UUID.randomUUID();
		ChatTestSupport.StreamResult result = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), UUID.randomUUID(), runId, true,
				"Synthetic absent usage");

		assertThat(ChatTestSupport.events(result.body(), objectMapper).getLast().name())
			.isEqualTo("done");
		assertThat(jdbc.sql("select usage_state from model_attempt where run_id = :runId")
			.param("runId", runId)
			.query(String.class)
			.single()).isEqualTo("UNKNOWN");
		assertThat(jdbc.sql("select state from product_budget_guard where id = 1")
			.query(String.class).single()).isEqualTo("NORMAL");
	}

	@Test
	void exhaustedGlobalCallBudgetRejectsTheNextRequestBeforeAttemptOrHttp() throws Exception {
		jdbc.sql("update live_grant set max_calls = 1 where environment = 'PRODUCT'")
			.update();
		ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), UUID.randomUUID(), UUID.randomUUID(),
				true, "Synthetic consume the only slot");
		assertThat(stub.requestCount()).isEqualTo(1);
		assertThat(count("select count(*) from model_attempt")).isEqualTo(1);

		ChatTestSupport.StreamResult rejected = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), UUID.randomUUID(), UUID.randomUUID(),
				true, "Synthetic rejected after exhausted budget");
		assertThat(ChatTestSupport.events(rejected.body(), objectMapper).getLast().data()
			.path("code").asText()).isEqualTo("budget_exhausted");
		assertThat(count("select count(*) from model_attempt")).isEqualTo(1);
		assertThat(stub.requestCount()).isEqualTo(1);
	}

	private static String usageFrame(int prompt, int completion, int hit, int miss) {
		return "{\"id\":\"chatcmpl-stub\",\"object\":\"chat.completion.chunk\","
				+ "\"created\":1,\"model\":\"deepseek-flash\",\"choices\":[],"
				+ "\"usage\":{\"prompt_tokens\":" + prompt + ",\"completion_tokens\":"
				+ completion + ",\"total_tokens\":" + (prompt + completion)
				+ ",\"prompt_cache_hit_tokens\":" + hit
				+ ",\"prompt_cache_miss_tokens\":" + miss + "}}";
	}

	private static String chunkWith(String choices, String usage) {
		return "{\"id\":\"chatcmpl-stub\",\"object\":\"chat.completion.chunk\","
				+ "\"created\":1,\"model\":\"deepseek-flash\",\"choices\":" + choices
				+ ",\"usage\":" + usage + "}";
	}

	private int count(String sql) {
		return jdbc.sql(sql).query(Integer.class).single();
	}

	private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
			rawLiveRequest(ChatTestSupport.CsrfProof csrf, UUID conversationId, UUID runId,
					String externalProviderConfirmed) {
		String confirmation = externalProviderConfirmed == null
				? "" : ",\"externalProviderConfirmed\":" + externalProviderConfirmed;
		String body = "{\"conversationId\":\"" + conversationId
				+ "\",\"runId\":\"" + runId
				+ "\",\"newConversation\":true,\"message\":\"Synthetic strict boolean\""
				+ ",\"fixtureId\":null,\"confirmedMode\":\"LIVE\"" + confirmation + "}";
		return post("/api/chat")
			.header(HttpHeaders.HOST, ChatTestSupport.HOST)
			.header(HttpHeaders.ORIGIN, ChatTestSupport.ORIGIN)
			.header(ChatTestSupport.CSRF_HEADER, csrf.token())
			.cookie(csrf.cookie())
			.with(ChatTestSupport.account())
			.contentType(MediaType.APPLICATION_JSON)
			.content(body);
	}

	private record Settlement(BigDecimal cost, long input, int output, int cached) {
	}

	private record Anomaly(String failureCode, String anomalyState) {
	}

	private record OverReservation(String usageState, String costState, BigDecimal actualCost,
			BigDecimal reservedCost, String anomalyState) {
	}

	private record UsageAnomalyAttempt(String providerResult, String failureCode,
			String usageState, String costState, BigDecimal actualCost, BigDecimal reservedCost,
			String anomalyState, boolean settled) {
	}

	private record OrdinaryFailure(String providerResult, String failureCode, String usageState,
			String costState, String anomalyState) {
	}

	private record GrantState(String state, boolean hasRevokedAt) {
	}

	@TestConfiguration
	static class ProductStubConfiguration {

		@Bean(destroyMethod = "close")
		DeterministicOpenAiStub productOpenAiStub() throws IOException {
			return DeterministicOpenAiStub.start((exchange, request) ->
					DeterministicOpenAiStub.fail(exchange, 500, "not_configured"));
		}

		@Bean
		@Primary
		ChatModelClient productStubChatModelClient(DeterministicOpenAiStub productOpenAiStub,
				ChatProperties chatProperties) {
			WebClientChatModelClient delegate = new WebClientChatModelClient(
					productOpenAiStub.baseUrl(), ProductLiveContract.MODEL,
					"Synthetic product system prompt.", "test-only", Duration.ofSeconds(3),
					Duration.ofSeconds(3), chatProperties.maxOutputTokens());
			return new GrantedChatModelClient(delegate, ChatMode.LIVE,
					ProductLiveContract.MODEL + "-stub", ProductLiveContract.PROVIDER_HOST,
					ProductLiveContract.MODEL, "Synthetic product system prompt.",
					chatProperties.deadline(), ProductLiveContract.DATA_POLICY);
		}
	}
}
