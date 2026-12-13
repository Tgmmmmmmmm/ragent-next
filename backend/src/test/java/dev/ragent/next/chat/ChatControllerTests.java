package dev.ragent.next.chat;

import static dev.ragent.next.chat.ChatTestSupport.CSRF_HEADER;
import static dev.ragent.next.chat.ChatTestSupport.HOST;
import static dev.ragent.next.chat.ChatTestSupport.ORIGIN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(LegacyChatTestConfiguration.class)
class ChatControllerTests extends PostgresIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private ChatStore store;

	@Test
	void streamsStrictOrderedProtocol() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		ChatTestSupport.CsrfProof csrf = ChatTestSupport.nonce(mockMvc, objectMapper);

		ChatTestSupport.StreamResult result = ChatTestSupport.stream(mockMvc, objectMapper, csrf,
				conversationId, runId, true, "Synthetic streaming question");

		List<ChatTestSupport.Event> events = ChatTestSupport.events(result.body(), objectMapper);
		assertThat(events).hasSizeGreaterThan(2);
		assertThat(events.getFirst().name()).isEqualTo("started");
		assertThat(events.getLast().name()).isEqualTo("done");
		assertThat(events).extracting(ChatTestSupport.Event::name)
			.contains("chunk", "done")
			.doesNotContain("error", "cancelled");
		assertThat(events).allSatisfy(event -> assertThat(event.data().path("runId").asText())
			.isEqualTo(runId.toString()));
		assertThat(events).extracting(event -> event.data().path("sequence").asInt())
			.containsExactlyElementsOf(IntStream.rangeClosed(1, events.size()).boxed().toList());

		long chunks = events.stream().filter(event -> event.name().equals("chunk")).count();
		assertThat(events.getLast().data().path("chunks").asLong()).isEqualTo(chunks);
		assertThat(ChatTestSupport.streamText(events))
			.isEqualTo("Fake response to: Synthetic streaming question");
		assertThat(store.status(TEST_ACCOUNT_ID, conversationId, runId)).contains(RunStatus.SUCCEEDED);
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));
	}

	@Test
	void continuesAConversationAndFakeConsumesOnlySuccessfulHistory() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID firstRun = UUID.randomUUID();
		UUID secondRun = UUID.randomUUID();
		UUID otherConversation = UUID.randomUUID();
		UUID otherRun = UUID.randomUUID();

		ChatTestSupport.stream(mockMvc, objectMapper, ChatTestSupport.nonce(mockMvc, objectMapper),
				conversationId, firstRun, true, "Synthetic first");
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));

		ChatTestSupport.StreamResult second = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), conversationId, secondRun, false,
				"Synthetic second");
		assertThat(ChatTestSupport.streamText(ChatTestSupport.events(second.body(), objectMapper)))
			.contains("history=1")
			.contains("latest=Synthetic first");
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));

		ChatTestSupport.StreamResult other = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), otherConversation, otherRun, true,
				"Synthetic isolated");
		assertThat(ChatTestSupport.streamText(ChatTestSupport.events(other.body(), objectMapper)))
			.doesNotContain("history=");
		assertThat(store.history(TEST_ACCOUNT_ID, conversationId)).hasValueSatisfying(history -> assertThat(history).hasSize(2));
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, otherConversation));
	}

	@Test
	void reportsDuplicateRunAndIdempotencyConflictAsProblemDetails() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		String message = "Synthetic idempotency";
		ChatTestSupport.stream(mockMvc, objectMapper, ChatTestSupport.nonce(mockMvc, objectMapper),
				conversationId, runId, true, message);
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));

		ChatTestSupport.CsrfProof csrf = ChatTestSupport.nonce(mockMvc, objectMapper);
		MvcResult duplicate = mockMvc
			.perform(ChatTestSupport.chatRequest(csrf, conversationId, runId, true, message, objectMapper))
			.andExpect(status().isConflict())
			.andReturn();
		JsonNode duplicateProblem = objectMapper
			.readTree(duplicate.getResponse().getContentAsString(StandardCharsets.UTF_8));
		assertThat(duplicateProblem.path("code").asText()).isEqualTo("duplicate_run");
		assertThat(duplicateProblem.path("runId").asText()).isEqualTo(runId.toString());
		assertThat(duplicateProblem.path("runStatus").asText()).isEqualTo("SUCCEEDED");

		MvcResult conflict = mockMvc
			.perform(ChatTestSupport.chatRequest(ChatTestSupport.nonce(mockMvc, objectMapper),
					conversationId, runId, true, "Different synthetic message", objectMapper))
			.andExpect(status().isConflict())
			.andReturn();
		JsonNode conflictProblem = objectMapper
			.readTree(conflict.getResponse().getContentAsString(StandardCharsets.UTF_8));
		assertThat(conflictProblem.path("code").asText()).isEqualTo("idempotency_conflict");
		assertThat(conflictProblem.path("runId").asText()).isEqualTo(runId.toString());
		assertThat(conflictProblem.path("runStatus").asText()).isEqualTo("SUCCEEDED");
	}

	@Test
	void rejectsInvalidRequestFieldsAndUnknownConversation() throws Exception {
		ChatTestSupport.CsrfProof csrf = ChatTestSupport.nonce(mockMvc, objectMapper);
		mockMvc.perform(post("/api/chat")
				.header(HttpHeaders.HOST, HOST)
				.header(HttpHeaders.ORIGIN, ORIGIN)
				.header(CSRF_HEADER, csrf.token())
				.cookie(csrf.cookie())
				.with(ChatTestSupport.account())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"message\":\"missing ids\"}"))
			.andExpect(status().isBadRequest())
			.andExpect(content().string(containsString("invalid_request")));

		mockMvc.perform(post("/api/chat")
				.header(HttpHeaders.HOST, HOST)
				.header(HttpHeaders.ORIGIN, ORIGIN)
				.header(CSRF_HEADER, csrf.token())
				.cookie(csrf.cookie())
				.with(ChatTestSupport.account())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"conversationId\":\"not-a-uuid\",\"runId\":\"bad\","
						+ "\"newConversation\":true,\"message\":\"synthetic\"}"))
			.andExpect(status().isBadRequest());

		mockMvc.perform(post("/api/chat")
				.header(HttpHeaders.HOST, HOST)
				.header(HttpHeaders.ORIGIN, ORIGIN)
				.header(CSRF_HEADER, csrf.token())
				.cookie(csrf.cookie())
				.with(ChatTestSupport.account())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"conversationId\":\"" + UUID.randomUUID() + "\",\"runId\":\""
						+ UUID.randomUUID() + "\",\"newConversation\":false,"
						+ "\"message\":\"synthetic\",\"mode\":\"live\"}"))
			.andExpect(status().isBadRequest());

		MvcResult notFound = mockMvc
			.perform(ChatTestSupport.chatRequest(ChatTestSupport.nonce(mockMvc, objectMapper),
					UUID.randomUUID(), UUID.randomUUID(), false, "Synthetic expired", objectMapper))
			.andExpect(status().isNotFound())
			.andReturn();
		assertThat(objectMapper.readTree(notFound.getResponse().getContentAsString(StandardCharsets.UTF_8))
			.path("code")
			.asText())
			.isEqualTo("conversation_not_found");
	}

	@Test
	void rejectsBlankAndOversizedMessagesAndAcceptsEightThousandCodePoints() throws Exception {
		mockMvc.perform(ChatTestSupport.chatRequest(ChatTestSupport.nonce(mockMvc, objectMapper),
				UUID.randomUUID(), UUID.randomUUID(), true, " ", objectMapper))
			.andExpect(status().isBadRequest());

		mockMvc.perform(ChatTestSupport.chatRequest(ChatTestSupport.nonce(mockMvc, objectMapper),
				UUID.randomUUID(), UUID.randomUUID(), true, "😀".repeat(8001), objectMapper))
			.andExpect(status().isBadRequest());

		UUID conversationId = UUID.randomUUID();
		ChatTestSupport.StreamResult accepted = ChatTestSupport.stream(mockMvc, objectMapper,
				ChatTestSupport.nonce(mockMvc, objectMapper), conversationId, UUID.randomUUID(), true,
				"😀".repeat(8000));
		assertThat(accepted.body()).contains("event:done");
		ChatTestSupport.await(() -> !store.hasActiveExecution(TEST_ACCOUNT_ID, conversationId));
	}

	@Test
	void rejectsAnIngressSizedBodyAtTheDirectBackendBoundaryBeforeAdmission() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		mockMvc.perform(ChatTestSupport.chatRequest(ChatTestSupport.nonce(mockMvc, objectMapper),
				conversationId, runId, true, "x".repeat(129 * 1024), objectMapper))
			.andExpect(status().is(413))
			.andExpect(content().string(containsString("request_too_large")));
		assertThat(store.status(TEST_ACCOUNT_ID, conversationId, runId)).isEmpty();
		assertThat(store.history(TEST_ACCOUNT_ID, conversationId)).isEmpty();
	}

	@Test
	void rejectsAnOversizedEncodedPathAliasBeforeAdmission() throws Exception {
		UUID conversationId = UUID.randomUUID();
		UUID runId = UUID.randomUUID();
		mockMvc.perform(ChatTestSupport.chatRequest("/api/%63hat",
				ChatTestSupport.nonce(mockMvc, objectMapper), conversationId, runId, true,
				"x".repeat(129 * 1024), objectMapper))
			.andExpect(status().is(413))
			.andExpect(content().string(containsString("request_too_large")));
		assertThat(store.status(TEST_ACCOUNT_ID, conversationId, runId)).isEmpty();
		assertThat(store.history(TEST_ACCOUNT_ID, conversationId)).isEmpty();
	}

	@Test
	void rejectsUntrustedHostAndOriginAndRequiresNonce() throws Exception {
		mockMvc.perform(get("/api/chat/nonce").header(HttpHeaders.HOST, "attacker.example"))
			.andExpect(status().isBadRequest())
			.andExpect(content().string(containsString("Untrusted Host")));

		ChatTestSupport.CsrfProof csrf = ChatTestSupport.nonce(mockMvc, objectMapper);
		mockMvc.perform(post("/api/chat")
				.header(HttpHeaders.HOST, HOST)
				.header(HttpHeaders.ORIGIN, "https://attacker.example")
				.header(CSRF_HEADER, csrf.token())
				.cookie(csrf.cookie())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{}"))
			.andExpect(status().isBadRequest())
			.andExpect(content().string(containsString("Untrusted Origin")));

		mockMvc.perform(post("/api/chat")
				.header(HttpHeaders.HOST, HOST)
				.header(CSRF_HEADER, csrf.token())
				.cookie(csrf.cookie())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{}"))
			.andExpect(status().isBadRequest())
			.andExpect(content().string(containsString("Origin header is required")));

		mockMvc.perform(post("/api/chat")
				.header(HttpHeaders.HOST, HOST)
				.header(HttpHeaders.ORIGIN, ORIGIN)
				.contentType(MediaType.APPLICATION_JSON)
				.content("{}"))
			.andExpect(status().isForbidden());
	}

	@Test
	void emitsSecurityHeadersAndNoCorsPermission() throws Exception {
		mockMvc.perform(get("/api/chat/nonce").header(HttpHeaders.HOST, HOST))
			.andExpect(status().isOk())
			.andExpect(header().string("Content-Security-Policy", containsString("frame-ancestors 'none'")))
			.andExpect(header().string("Referrer-Policy", "no-referrer"));

		mockMvc.perform(options("/api/chat")
				.header(HttpHeaders.HOST, HOST)
				.header(HttpHeaders.ORIGIN, "https://attacker.example")
				.header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST"))
			.andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));
	}

	@Test
	void nonceExposesOnlyTheBoundedUiRuntimeContract() throws Exception {
		MvcResult result = mockMvc.perform(get("/api/chat/nonce").header(HttpHeaders.HOST, HOST))
			.andExpect(status().isOk())
			.andReturn();
		JsonNode nonce = objectMapper
			.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
		List<String> fields = new ArrayList<>(nonce.propertyNames());

		assertThat(fields).containsExactlyInAnyOrder("headerName", "parameterName", "token", "mode",
				"syntheticDataOnly", "externalProviderTransmission", "provider", "model",
				"dataPolicy", "streamTimeoutMs", "maxInputCodePoints", "ragMaxQueryCodePoints",
				"maxOutputCodePoints", "fixtures");
		assertThat(nonce.path("mode").asText()).isEqualTo("FAKE");
		assertThat(nonce.path("syntheticDataOnly").asBoolean()).isTrue();
		assertThat(nonce.path("ragMaxQueryCodePoints").asInt()).isEqualTo(2000);
		assertThat(nonce.path("fixtures").isArray()).isTrue();
		assertThat(fields).noneMatch(field -> field.toLowerCase().contains("endpoint")
				|| field.toLowerCase().contains("key"));
	}

}
