package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import dev.ragent.next.chat.ChatPurpose;
import dev.ragent.next.chat.ChatRequest;
import dev.ragent.next.chat.RagEvidence;
import dev.ragent.next.chat.RagRetriever;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariables;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

@EnabledIfEnvironmentVariables({
		@EnabledIfEnvironmentVariable(named = "RAGENT_OLLAMA_EVAL_URL", matches = ".+"),
		@EnabledIfEnvironmentVariable(named = "RAGENT_RAG_STUB_URL", matches = ".+")
})
@Timeout(300)
class LocalRagEvaluationTests extends KnowledgeIntegrationTest {

	private static final Duration RETRIEVAL_TIMEOUT = Duration.ofSeconds(30);
	private static final int TOP_K = 5;
	private static final String MODEL = "qwen3-embedding:0.6b";
	private static final String DIGEST =
			"ac6da0dfba84a81fdbfbaf330198c33cd77c4cdfc53e8bc50eb581914a15621d";

	@Autowired
	private KnowledgeSearchService search;

	@Autowired
	private RagRetriever retriever;

	@DynamicPropertySource
	static void realLocalRagProperties(DynamicPropertyRegistry registry) {
		String ollamaUrl = requiredEnvironment("RAGENT_OLLAMA_EVAL_URL");
		String stubUrl = requiredEnvironment("RAGENT_RAG_STUB_URL");
		String stubHost = URI.create(stubUrl).getHost();
		registry.add("app.knowledge.embedding.mode", () -> "ollama");
		registry.add("app.knowledge.embedding.base-url", () -> ollamaUrl);
		registry.add("app.knowledge.embedding.model", () -> MODEL);
		registry.add("app.knowledge.embedding.model-digest", () -> DIGEST);
		registry.add("app.knowledge.embedding.dimension", () -> 1024);
		registry.add("app.knowledge.embedding.timeout", () -> "30s");
		registry.add("app.knowledge.embedding.batch-size", () -> 4);
		registry.add("app.chat.mode", () -> "stub");
		registry.add("app.chat.stub.base-url", () -> stubUrl);
		registry.add("app.chat.stub.allowed-host", () -> stubHost);
		registry.add("app.chat.stub.max-calls", () -> 4);
		registry.add("app.chat.stub.max-cost-usd", () -> "0.10");
		registry.add("app.chat.deadline", () -> "15s");
		registry.add("app.chat.emission-timeout", () -> "18s");
		registry.add("spring.mvc.async.request-timeout", () -> "18s");
	}

	@Test
	void evaluatesTheFixedDatasetAndCompletesLocalGroundedAnswers() throws Exception {
		JsonNode dataset = loadDataset("/rag/eval/synthetic-basic-v1.json");
		UUID accountId = createAccount("knowledge-f17-eval");
		UUID knowledgeBaseId = knowledge.create(accountId, "F-17 fixed RAG evaluation").id();
		Map<String, UUID> documentIds = new LinkedHashMap<>();

		for (JsonNode document : dataset.path("documents")) {
			DocumentView uploaded = knowledge.upload(accountId, knowledgeBaseId,
					document.path("filename").asText(),
					document.path("text").asText().getBytes(StandardCharsets.UTF_8));
			awaitReady(accountId, knowledgeBaseId, uploaded.id());
			documentIds.put(document.path("id").asText(), uploaded.id());
		}

		Map<UUID, String> logicalDocumentIds = new LinkedHashMap<>();
		documentIds.forEach((logicalId, documentId) -> logicalDocumentIds.put(documentId, logicalId));
		int answerable = 0;
		int noAnswer = 0;
		int preHits = 0;
		int postHits = 0;
		int answerableWithExtraEvidence = 0;
		int extraEvidenceItems = 0;
		int noAnswerRefusals = 0;
		double preReciprocalRank = 0;
		double postReciprocalRank = 0;
		List<String> misses = new ArrayList<>();

		for (JsonNode question : dataset.path("questions")) {
			String id = question.path("id").asText();
			String category = question.path("category").asText();
			String query = question.path("question").asText();
			boolean answerableQuestion = question.path("answerable").asBoolean();
			UUID expectedDocumentId = answerableQuestion
					? documentIds.get(question.path("expectedDocumentId").asText()) : null;
			List<KnowledgeSearchHit> candidates = search.search(accountId, knowledgeBaseId,
					new KnowledgeSearchRequest(query, TOP_K), RETRIEVAL_TIMEOUT);
			List<RagEvidence> gated = retriever.retrieve(accountId, knowledgeBaseId, query,
					TOP_K, RETRIEVAL_TIMEOUT);
			int preRank = rank(candidates.stream().map(KnowledgeSearchHit::documentId).toList(),
					expectedDocumentId);
			int postRank = rank(gated.stream().map(RagEvidence::documentId).toList(),
					expectedDocumentId);
			double topScore = candidates.isEmpty() ? 0 : candidates.getFirst().score();
			String topDocument = candidates.isEmpty() ? "none"
					: logicalDocumentIds.getOrDefault(candidates.getFirst().documentId(), "unknown");

			if (answerableQuestion) {
				answerable++;
				if (preRank > 0) {
					preHits++;
					preReciprocalRank += 1.0 / preRank;
				}
				if (postRank > 0) {
					postHits++;
					postReciprocalRank += 1.0 / postRank;
				}
				long extras = gated.stream()
					.filter(item -> !item.documentId().equals(expectedDocumentId))
					.count();
				if (extras > 0) {
					answerableWithExtraEvidence++;
					extraEvidenceItems += Math.toIntExact(extras);
				}
				if (preRank == 0 || postRank == 0) {
					misses.add("%s(expected=%s,pre=%s,post=%s,top=%s@%.6f)".formatted(
							id, question.path("expectedDocumentId").asText(),
							rankLabel(preRank), rankLabel(postRank), topDocument, topScore));
				}
			}
			else {
				noAnswer++;
				if (gated.isEmpty()) {
					noAnswerRefusals++;
				}
			}

			System.out.printf(
					"RAG_EVAL question=%s category=%s pre_rank=%s post_rank=%s top_doc=%s "
							+ "top_score=%.6f gated=%d%n",
					id, category, rankLabel(preRank), rankLabel(postRank), topDocument, topScore,
					gated.size());
		}

		System.out.printf(
				"RAG_EVAL_SUMMARY total=40 answerable=%d no_answer=%d pre_hit5=%d/%d "
						+ "post_hit5=%d/%d pre_mrr5=%.6f post_mrr5=%.6f "
						+ "no_answer_gate_refusal=%d/%d answerable_with_extra_evidence=%d "
						+ "extra_evidence_items=%d%n",
				answerable, noAnswer, preHits, answerable, postHits, answerable,
				preReciprocalRank / answerable, postReciprocalRank / answerable,
				noAnswerRefusals, noAnswer, answerableWithExtraEvidence, extraEvidenceItems);
		System.out.println("RAG_EVAL_MISSES " + (misses.isEmpty() ? "none" : String.join(",", misses)));

		assertThat(answerable).isEqualTo(32);
		assertThat(noAnswer).isEqualTo(8);
		assertThat(documentIds).hasSize(10);
		assertThat((double) postHits / answerable).isGreaterThanOrEqualTo(0.90);
		assertThat((double) noAnswerRefusals / noAnswer).isGreaterThanOrEqualTo(0.90);

		completeGroundedWorkflow(knowledgeBaseId, "q01",
				"How long do standard returns take?", documentIds.get("refund"));
		completeNoAnswerWorkflow(knowledgeBaseId,
				"What is the synthetic loyalty reward expiration period?");
	}

	@Test
	void validatesTheGateOnIndependentSyntheticCalibrationSamples() throws Exception {
		JsonNode dataset = loadDataset("/rag/eval/f17-gate-calibration-v1.json");
		UUID accountId = createAccount("knowledge-f17-gate-calibration");
		UUID knowledgeBaseId = knowledge.create(accountId, "F-17 independent gate calibration").id();
		Map<String, UUID> documentIds = new LinkedHashMap<>();
		for (JsonNode document : dataset.path("documents")) {
			DocumentView uploaded = knowledge.upload(accountId, knowledgeBaseId,
					document.path("filename").asText(),
					document.path("text").asText().getBytes(StandardCharsets.UTF_8));
			awaitReady(accountId, knowledgeBaseId, uploaded.id());
			documentIds.put(document.path("id").asText(), uploaded.id());
		}

		int answerable = 0;
		int noAnswer = 0;
		int postHits = 0;
		int noAnswerRefusals = 0;
		Map<UUID, String> logicalDocumentIds = new LinkedHashMap<>();
		documentIds.forEach((logicalId, documentId) -> logicalDocumentIds.put(documentId, logicalId));
		for (JsonNode question : dataset.path("questions")) {
			String query = question.path("question").asText();
			boolean answerableQuestion = question.path("answerable").asBoolean();
			List<KnowledgeSearchHit> candidates = search.search(accountId, knowledgeBaseId,
					new KnowledgeSearchRequest(query, TOP_K), RETRIEVAL_TIMEOUT);
			List<RagEvidence> gated = retriever.retrieve(accountId, knowledgeBaseId, query,
					TOP_K, RETRIEVAL_TIMEOUT);
			String topDocument = candidates.isEmpty() ? "none"
					: logicalDocumentIds.getOrDefault(candidates.getFirst().documentId(), "unknown");
			double topScore = candidates.isEmpty() ? 0 : candidates.getFirst().score();
			if (answerableQuestion) {
				answerable++;
				UUID expectedDocumentId = documentIds.get(
						question.path("expectedDocumentId").asText());
				int postRank = rank(gated.stream().map(RagEvidence::documentId).toList(),
						expectedDocumentId);
				if (postRank > 0) {
					postHits++;
				}
				System.out.printf(
						"RAG_GATE_CALIBRATION question=%s post_rank=%s gated=%d "
								+ "top_doc=%s top_score=%.6f%n",
						question.path("id").asText(), rankLabel(postRank), gated.size(),
						topDocument, topScore);
			}
			else {
				noAnswer++;
				if (gated.isEmpty()) {
					noAnswerRefusals++;
				}
				System.out.printf(
						"RAG_GATE_CALIBRATION question=%s no_answer=true gated=%d "
								+ "top_doc=%s top_score=%.6f gated_docs=%s%n",
						question.path("id").asText(), gated.size(), topDocument, topScore,
						gated.stream()
							.map(item -> logicalDocumentIds.getOrDefault(item.documentId(), "unknown")
									+ "@%.6f".formatted(item.score()))
							.toList());
			}
		}
		System.out.printf(
				"RAG_GATE_CALIBRATION_SUMMARY answerable_hit5=%d/%d no_answer_refusal=%d/%d%n",
				postHits, answerable, noAnswerRefusals, noAnswer);
		assertThat(postHits).isEqualTo(answerable);
		assertThat(noAnswerRefusals).isEqualTo(noAnswer);
	}

	private void completeGroundedWorkflow(UUID knowledgeBaseId, String questionId,
			String question, UUID expectedDocumentId) throws Exception {
		KnowledgeTestSupport.LoginResult login = KnowledgeTestSupport.login(mockMvc,
				objectMapper, "knowledge-f17-eval", PASSWORD);
		KnowledgeTestSupport.CsrfProof csrf = KnowledgeTestSupport.nonce(mockMvc,
				objectMapper, login.session());
		UUID conversationId = createRagConversation(login, csrf, knowledgeBaseId);
		JsonNode done = stream(login, csrf, conversationId, UUID.randomUUID(), question);

		assertThat(done.path("citations")).isNotEmpty();
		assertThat(done.path("citations").get(0).path("documentId").asText())
			.isEqualTo(expectedDocumentId.toString());
		assertThat(done.path("citations").get(0).path("filename").asText())
			.isEqualTo("refund-policy.md");
		System.out.printf("RAG_WORKFLOW question=%s status=done citations=%d%n", questionId,
				done.path("citations").size());
	}

	private void completeNoAnswerWorkflow(UUID knowledgeBaseId, String question)
			throws Exception {
		KnowledgeTestSupport.LoginResult login = KnowledgeTestSupport.login(mockMvc,
				objectMapper, "knowledge-f17-eval", PASSWORD);
		KnowledgeTestSupport.CsrfProof csrf = KnowledgeTestSupport.nonce(mockMvc,
				objectMapper, login.session());
		UUID conversationId = createRagConversation(login, csrf, knowledgeBaseId);
		JsonNode done = stream(login, csrf, conversationId, UUID.randomUUID(), question);

		assertThat(done.path("citations")).isEmpty();
		System.out.printf("RAG_WORKFLOW question=q33 status=done citations=0 no_answer=true%n");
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
		return UUID.fromString(objectMapper.readTree(
				created.getResponse().getContentAsString(StandardCharsets.UTF_8))
			.path("id")
			.asText());
	}

	private JsonNode stream(KnowledgeTestSupport.LoginResult login,
			KnowledgeTestSupport.CsrfProof csrf, UUID conversationId, UUID runId, String message)
			throws Exception {
		ChatRequest request = new ChatRequest(conversationId, runId, false, message, null,
				"STUB", false, ChatPurpose.RAG.name(), null);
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
		result.getAsyncResult(TimeUnit.SECONDS.toMillis(20));
		MvcResult dispatched = mockMvc.perform(asyncDispatch(result))
			.andExpect(status().isOk())
			.andReturn();
		String body = dispatched.getResponse().getContentAsString(StandardCharsets.UTF_8);
		return events(body).stream()
			.filter(event -> "done".equals(event.path("event").asText()))
			.map(event -> event.path("data"))
			.findFirst()
			.orElseThrow(() -> new AssertionError("RAG stream did not complete: " + body));
	}

	private List<JsonNode> events(String stream) throws Exception {
		List<JsonNode> events = new ArrayList<>();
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

	private JsonNode loadDataset(String resource) throws Exception {
		try (InputStream input = getClass().getResourceAsStream(resource)) {
			assertThat(input).isNotNull();
			return objectMapper.readTree(input);
		}
	}

	private DocumentView awaitReady(UUID accountId, UUID knowledgeBaseId, UUID documentId)
			throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
		while (System.nanoTime() < deadline) {
			DocumentView document = knowledge.document(accountId, knowledgeBaseId, documentId);
			if ("READY".equals(document.status())
					&& "READY".equals(document.versionStatus())) {
				return document;
			}
			if ("FAILED".equals(document.status())
					|| "FAILED".equals(document.versionStatus())) {
				throw new AssertionError("Knowledge document failed during real Ollama ingestion: "
						+ document.failureCode());
			}
			Thread.sleep(50);
		}
		throw new AssertionError("Knowledge document did not become READY within 120 seconds");
	}

	private static int rank(List<UUID> documentIds, UUID expectedDocumentId) {
		if (expectedDocumentId == null) {
			return 0;
		}
		int index = documentIds.indexOf(expectedDocumentId);
		return index < 0 ? 0 : index + 1;
	}

	private static String rankLabel(int rank) {
		return rank == 0 ? "miss" : Integer.toString(rank);
	}

	private static String requiredEnvironment(String name) {
		String value = System.getenv(name);
		if (value == null || value.isBlank()) {
			throw new IllegalStateException(name + " is required");
		}
		return value;
	}
}
