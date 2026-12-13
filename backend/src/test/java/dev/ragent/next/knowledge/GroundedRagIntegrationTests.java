package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

class GroundedRagIntegrationTests extends KnowledgeIntegrationTest {

	@Test
	void answersWithServerAssignedCitationsAndPersistsDeletionAwareHistory() throws Exception {
		UUID accountId = createAccount("knowledge-rag");
		UUID knowledgeBaseId = knowledge.create(accountId, "RAG library").id();
		DocumentView uploaded = knowledge.upload(accountId, knowledgeBaseId, "refund.md",
				"Synthetic refunds are returned to the original payment method within five days."
					.getBytes(StandardCharsets.UTF_8));
		DocumentView ready = awaitReady(accountId, knowledgeBaseId, uploaded.id());
		KnowledgeTestSupport.LoginResult login = KnowledgeTestSupport.login(mockMvc,
				objectMapper, "knowledge-rag", PASSWORD);
		KnowledgeTestSupport.CsrfProof csrf = KnowledgeTestSupport.nonce(mockMvc,
				objectMapper, login.session());
		UUID conversationId = createRagConversation(login, csrf, knowledgeBaseId);
		UUID runId = UUID.randomUUID();

		JsonNode done = stream(login, csrf, conversationId, runId,
				"Where is a synthetic refund returned?");

		assertThat(done.path("citations")).hasSize(1);
		assertThat(done.path("citations").get(0).path("index").asInt()).isEqualTo(1);
		JsonNode citations = historyCitations(login, conversationId);
		assertThat(citations).hasSize(1);
		assertThat(citations.get(0).path("chunkId").asText()).isNotBlank();
		assertThat(citations.get(0).path("deleted").asBoolean()).isFalse();
		assertThat(citations.get(0).path("historicalVersion").asBoolean()).isFalse();

		JsonNode second = stream(login, csrf, conversationId, UUID.randomUUID(),
				"Where is a synthetic refund returned again?");
		assertThat(second.path("citations")).hasSize(1);
		assertThat(jdbc.sql("""
				select assistant_message from chat_turn
				where conversation_id = :conversationId and sequence = 2
				""")
			.param("conversationId", conversationId)
			.query(String.class)
			.single()).doesNotContain("history=");

		knowledge.deleteDocument(accountId, knowledgeBaseId, uploaded.id());
		JsonNode deleted = historyCitations(login, conversationId);
		assertThat(deleted.get(0).path("deleted").asBoolean()).isTrue();
		assertThat(deleted.get(0).path("chunkId").asText())
			.isEqualTo(citations.get(0).path("chunkId").asText());
	}

	@Test
	void refusesWithoutGenerationWhenEvidenceGateFindsNothing() throws Exception {
		UUID accountId = createAccount("knowledge-rag-refusal");
		UUID knowledgeBaseId = knowledge.create(accountId, "RAG refusal library").id();
		DocumentView uploaded = knowledge.upload(accountId, knowledgeBaseId, "refund.md",
				"Synthetic refunds return to the original payment method within five days."
					.getBytes(StandardCharsets.UTF_8));
		awaitReady(accountId, knowledgeBaseId, uploaded.id());
		KnowledgeTestSupport.LoginResult login = KnowledgeTestSupport.login(mockMvc,
				objectMapper, "knowledge-rag-refusal", PASSWORD);
		KnowledgeTestSupport.CsrfProof csrf = KnowledgeTestSupport.nonce(mockMvc,
				objectMapper, login.session());
		UUID conversationId = createRagConversation(login, csrf, knowledgeBaseId);

		JsonNode done = stream(login, csrf, conversationId, UUID.randomUUID(),
				"synthetic loyalty reward expiration period");

		assertThat(done.path("citations")).isEmpty();
		assertThat(jdbc.sql("""
				select count(*) from model_attempt a
				join chat_run r on r.id = a.run_id
				where r.conversation_id = :conversationId
				""")
			.param("conversationId", conversationId)
			.query(Long.class)
			.single()).isZero();
		assertThat(historyCitations(login, conversationId)).isEmpty();
	}

	@Test
	void rejectsCrossAccountKnowledgeBindingsForRagConversations() throws Exception {
		UUID aliceId = createAccount("knowledge-rag-alice");
		UUID knowledgeBaseId = knowledge.create(aliceId, "Alice private library").id();
		createAccount("knowledge-rag-bob");
		KnowledgeTestSupport.LoginResult bob = KnowledgeTestSupport.login(mockMvc,
				objectMapper, "knowledge-rag-bob", PASSWORD);
		KnowledgeTestSupport.CsrfProof csrf = KnowledgeTestSupport.nonce(mockMvc,
				objectMapper, bob.session());

		mockMvc.perform(post("/api/conversations")
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, KnowledgeTestSupport.ORIGIN)
				.header(KnowledgeTestSupport.CSRF_HEADER, csrf.token())
				.cookie(csrf.cookie())
				.session(bob.session())
				.contentType(MediaType.APPLICATION_JSON)
				.content(objectMapper.writeValueAsString(Map.of(
						"purpose", "RAG", "knowledgeBaseId", knowledgeBaseId))))
			.andExpect(status().isNotFound());

		assertThat(jdbc.sql("""
				select count(*) from conversation c
				join account a on a.id = c.account_id
				where a.username = 'knowledge-rag-bob' and c.purpose = 'RAG'
				""")
			.query(Long.class)
			.single()).isZero();
	}

	@Test
	void appliesTheRetrievalQueryLengthLimitBeforeCreatingARun() throws Exception {
		UUID accountId = createAccount("knowledge-rag-length");
		UUID knowledgeBaseId = knowledge.create(accountId, "RAG length library").id();
		KnowledgeTestSupport.LoginResult login = KnowledgeTestSupport.login(mockMvc,
				objectMapper, "knowledge-rag-length", PASSWORD);
		KnowledgeTestSupport.CsrfProof csrf = KnowledgeTestSupport.nonce(mockMvc,
				objectMapper, login.session());
		UUID conversationId = createRagConversation(login, csrf, knowledgeBaseId);
		UUID runId = UUID.randomUUID();

		MvcResult rejected = mockMvc.perform(post("/api/chat")
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, KnowledgeTestSupport.ORIGIN)
				.header(KnowledgeTestSupport.CSRF_HEADER, csrf.token())
				.cookie(csrf.cookie())
				.session(login.session())
				.contentType(MediaType.APPLICATION_JSON)
				.content(objectMapper.writeValueAsString(Map.of(
						"conversationId", conversationId,
						"runId", runId,
						"newConversation", false,
						"message", "a".repeat(KnowledgeSearchService.MAX_QUERY_CODE_POINTS + 1),
						"confirmedMode", "FAKE",
						"externalProviderConfirmed", false,
						"purpose", "RAG"))))
			.andExpect(status().isBadRequest())
			.andReturn();
		assertThat(json(rejected).path("code").asText()).isEqualTo("invalid_message");

		assertThat(jdbc.sql("select count(*) from chat_run where id = :runId")
			.param("runId", runId)
			.query(Long.class)
			.single()).isZero();
	}

	private UUID createRagConversation(KnowledgeTestSupport.LoginResult login,
			KnowledgeTestSupport.CsrfProof csrf, UUID knowledgeBaseId) throws Exception {
		MvcResult created = mockMvc.perform(post("/api/conversations")
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, KnowledgeTestSupport.ORIGIN)
				.header(KnowledgeTestSupport.CSRF_HEADER, csrf.token())
				.cookie(csrf.cookie())
				.session(login.session())
				.contentType(MediaType.APPLICATION_JSON)
				.content(objectMapper.writeValueAsString(Map.of(
						"purpose", "RAG", "knowledgeBaseId", knowledgeBaseId))))
			.andExpect(status().isCreated())
			.andReturn();
		JsonNode body = json(created);
		assertThat(body.path("purpose").asText()).isEqualTo("RAG");
		return UUID.fromString(body.path("id").asText());
	}

	private JsonNode stream(KnowledgeTestSupport.LoginResult login,
			KnowledgeTestSupport.CsrfProof csrf, UUID conversationId, UUID runId, String message)
			throws Exception {
		Map<String, Object> request = new LinkedHashMap<>();
		request.put("conversationId", conversationId);
		request.put("runId", runId);
		request.put("newConversation", false);
		request.put("message", message);
		request.put("confirmedMode", "FAKE");
		request.put("externalProviderConfirmed", false);
		request.put("purpose", "RAG");
		MvcResult result = mockMvc.perform(post("/api/chat")
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, KnowledgeTestSupport.ORIGIN)
				.header(KnowledgeTestSupport.CSRF_HEADER, csrf.token())
				.cookie(csrf.cookie())
				.session(login.session())
				.contentType(MediaType.APPLICATION_JSON)
				.content(objectMapper.writeValueAsString(request)))
			.andExpect(request().asyncStarted())
			.andReturn();
		result.getAsyncResult(TimeUnit.SECONDS.toMillis(5));
		MvcResult dispatched = mockMvc.perform(asyncDispatch(result))
			.andExpect(status().isOk())
			.andReturn();
		String stream = dispatched.getResponse().getContentAsString(StandardCharsets.UTF_8);
		return events(stream).stream()
			.filter(event -> "done".equals(event.path("event").asText()))
			.map(event -> event.path("data"))
			.findFirst()
			.orElseThrow(() -> new AssertionError("RAG stream did not complete: " + stream));
	}

	private tools.jackson.databind.node.ArrayNode historyCitations(
			KnowledgeTestSupport.LoginResult login, UUID conversationId) throws Exception {
		MvcResult result = mockMvc.perform(get(
				"/api/conversations/{id}/turns?page=0&size=50", conversationId)
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.session(login.session()))
			.andExpect(status().isOk())
			.andReturn();
		return (tools.jackson.databind.node.ArrayNode) json(result).path("items").get(0)
			.path("citations");
	}

	private java.util.List<JsonNode> events(String stream) throws Exception {
		java.util.List<JsonNode> events = new java.util.ArrayList<>();
		for (String frame : stream.replace("\r\n", "\n").split("\n\n")) {
			String event = null;
			String data = null;
			for (String line : frame.split("\n")) {
				if (line.startsWith("event:")) {
					event = line.substring(6).strip();
				}
				else if (line.startsWith("data:")) {
					data = line.substring(5).strip();
				}
			}
			if (event != null && data != null) {
				Map<String, Object> item = new LinkedHashMap<>();
				item.put("event", event);
				item.put("data", objectMapper.readTree(data));
				events.add(objectMapper.valueToTree(item));
			}
		}
		return events;
	}

	private JsonNode json(MvcResult result) throws Exception {
		return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
	}

	private DocumentView awaitReady(UUID accountId, UUID knowledgeBaseId, UUID documentId)
			throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (System.nanoTime() < deadline) {
			DocumentView document = knowledge.document(accountId, knowledgeBaseId, documentId);
			if ("READY".equals(document.status())
					&& "READY".equals(document.versionStatus())) {
				return document;
			}
			Thread.sleep(25);
		}
		throw new AssertionError("Knowledge document did not become READY");
	}
}
