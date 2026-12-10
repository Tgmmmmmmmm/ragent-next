package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {
		"app.chat.mode=stub",
		"app.chat.chunk-delay=0ms",
		"app.chat.deadline=5s",
		"app.chat.stub.allowed-host=127.0.0.1",
		"app.chat.stub.model=deepseek-flash",
		"app.chat.stub.dummy-key=dummy-local-key",
		"app.chat.stub.grant-key=f11-stub-integration",
		"app.chat.stub.max-calls=8",
		"app.chat.stub.max-input-tokens=32768",
		"app.chat.stub.max-output-tokens=4096",
		"app.chat.stub.max-cost-usd=1.00",
		"app.chat.stub.input-usd-per-token=0.000001",
		"app.chat.stub.output-usd-per-token=0.000002",
		"app.chat.stub.connect-timeout=2s",
		"app.chat.stub.response-timeout=3s"
})
@AutoConfigureMockMvc
@Timeout(25)
class StubPersistentExecutionTests extends PostgresIntegrationTest {

	private static final DeterministicOpenAiStub STUB = startStub();

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private ChatStore store;

	@DynamicPropertySource
	static void stubProperties(DynamicPropertyRegistry registry) {
		registry.add("app.chat.stub.base-url", STUB::baseUrl);
	}

	@BeforeEach
	void resetStub() {
		jdbc.sql("""
				update live_grant
				set state = 'ACTIVE', valid_from = now() - interval '1 minute',
					expires_at = now() + interval '1 day', updated_at = now()
				where grant_key = 'f11-stub-integration'
				""").update();
		STUB.reset((exchange, request) -> DeterministicOpenAiStub.sse(exchange,
				List.of(DeterministicOpenAiStub.roleChunk(),
						DeterministicOpenAiStub.textChunk("Budgeted stub answer"),
						DeterministicOpenAiStub.stopChunkWithUsage(), "[DONE]")));
	}

	@AfterAll
	static void closeStub() {
		STUB.close();
	}

	@Test
	void commitsAttemptAndKnownUsageThroughRealHttpOnlyAfterPersistentAdmission() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();

		ChatTestSupport.StreamResult result = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), conversationId, runId, true,
				"Synthetic persistent Stub");

		assertThat(ChatTestSupport.events(result.body(), objectMapper).getLast().name())
			.isEqualTo("done");
		assertThat(ChatTestSupport.streamText(ChatTestSupport.events(result.body(), objectMapper)))
			.isEqualTo("Budgeted stub answer");
		assertThat(STUB.requestCount()).isEqualTo(1);
		AttemptRow row = jdbc.sql("""
				select a.dispatch_state, a.dispatch_started_at, a.provider_result,
					a.usage_state, a.cost_state, a.input_tokens, a.output_tokens,
					a.reserved_cost_usd, a.actual_cost_usd
				from model_attempt a
				where a.run_id = :runId
				""")
			.param("runId", runId)
			.query((rs, index) -> new AttemptRow(rs.getString("dispatch_state"),
					rs.getTimestamp("dispatch_started_at") != null,
					rs.getString("provider_result"), rs.getString("usage_state"),
					rs.getString("cost_state"), rs.getInt("input_tokens"),
					rs.getInt("output_tokens"), rs.getBigDecimal("reserved_cost_usd"),
					rs.getBigDecimal("actual_cost_usd")))
			.single();
		assertThat(row.dispatchState()).isEqualTo("FINISHED");
		assertThat(row.started()).isTrue();
		assertThat(row.providerResult()).isEqualTo("SUCCEEDED");
		assertThat(row.usageState()).isEqualTo("KNOWN");
		assertThat(row.costState()).isEqualTo("KNOWN");
		assertThat(row.inputTokens()).isEqualTo(11);
		assertThat(row.outputTokens()).isEqualTo(2);
		assertThat(row.reservedCost()).isGreaterThan(row.actualCost());
		assertThat(row.actualCost()).isEqualByComparingTo(new BigDecimal("0.000015000000"));
		assertThat(store.status(TEST_ACCOUNT_ID, conversationId, runId)).contains(RunStatus.SUCCEEDED);
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));
	}

	@Test
	void revokedGrantAndUncertainAdmissionNeverReachTheStub() throws Exception {
		jdbc.sql("""
				update live_grant set state = 'REVOKED', updated_at = now()
				where grant_key = 'f11-stub-integration'
				""").update();
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();

		ChatTestSupport.StreamResult result = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), conversationId, runId, true,
				"Synthetic revoked before dispatch");

		List<ChatTestSupport.Event> events = ChatTestSupport.events(result.body(), objectMapper);
		assertThat(events.getLast().name()).isEqualTo("error");
		assertThat(events.getLast().data().path("code").asText()).isEqualTo("grant_revoked");
		assertThat(STUB.requestCount()).isZero();
		assertThat(jdbc.sql("select count(*) from model_attempt where run_id = :runId")
			.param("runId", runId)
			.query(Integer.class)
			.single()).isZero();
		assertThat(store.status(TEST_ACCOUNT_ID, conversationId, runId)).contains(RunStatus.FAILED);
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));
	}

	private static DeterministicOpenAiStub startStub() {
		try {
			return DeterministicOpenAiStub.start((exchange, request) ->
					DeterministicOpenAiStub.fail(exchange, 500, "not_configured"));
		}
		catch (IOException exception) {
			throw new ExceptionInInitializerError(exception);
		}
	}

	private record AttemptRow(String dispatchState, boolean started, String providerResult,
			String usageState, String costState, int inputTokens, int outputTokens,
			BigDecimal reservedCost, BigDecimal actualCost) {
	}
}
