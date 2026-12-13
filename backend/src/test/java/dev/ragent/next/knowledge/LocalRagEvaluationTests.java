package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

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
		int preAnyHits = 0;
		int postAnyHits = 0;
		int answerableWithExtraEvidence = 0;
		int extraEvidenceItems = 0;
		int noAnswerRefusals = 0;
		double preReciprocalRank = 0;
		double postReciprocalRank = 0;
		List<String> misses = new ArrayList<>();
		ObjectNode report = evaluationReport("observed", dataset);
		ArrayNode questionResults = report.putArray("questions");

		for (JsonNode question : dataset.path("questions")) {
			String id = question.path("id").asText();
			String category = question.path("category").asText();
			String query = question.path("question").asText();
			boolean answerableQuestion = question.path("answerable").asBoolean();
			Set<UUID> expectedDocumentIds = answerableQuestion
					? Set.of(documentIds.get(question.path("expectedDocumentId").asText()))
					: Set.of();
			List<KnowledgeSearchHit> candidates = search.search(accountId, knowledgeBaseId,
					new KnowledgeSearchRequest(query, TOP_K), RETRIEVAL_TIMEOUT);
			List<RagEvidence> gated = retriever.retrieve(accountId, knowledgeBaseId, query,
					TOP_K, RETRIEVAL_TIMEOUT);
			RagRetrievalMetrics.Result pre = RagRetrievalMetrics.calculate(
					candidates.stream().map(KnowledgeSearchHit::documentId).toList(),
					expectedDocumentIds);
			RagRetrievalMetrics.Result post = RagRetrievalMetrics.calculate(
					gated.stream().map(RagEvidence::documentId).toList(), expectedDocumentIds);
			int preRank = pre.firstExpectedRank();
			int postRank = post.firstExpectedRank();
			double topScore = candidates.isEmpty() ? 0 : candidates.getFirst().score();
			String topDocument = candidates.isEmpty() ? "none"
					: logicalDocumentIds.getOrDefault(candidates.getFirst().documentId(), "unknown");

			if (answerableQuestion) {
				answerable++;
				if (pre.anyHit()) {
					preAnyHits++;
				}
				if (post.anyHit()) {
					postAnyHits++;
				}
				if (pre.allEvidence()) {
					preHits++;
					preReciprocalRank += pre.reciprocalRank();
				}
				if (post.allEvidence()) {
					postHits++;
					postReciprocalRank += post.reciprocalRank();
				}
				long extras = gated.stream()
					.filter(item -> !expectedDocumentIds.contains(item.documentId()))
					.count();
				if (extras > 0) {
					answerableWithExtraEvidence++;
					extraEvidenceItems += Math.toIntExact(extras);
				}
				if (!pre.allEvidence() || !post.allEvidence()) {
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
			ObjectNode item = questionResults.addObject();
			item.put("id", id);
			item.put("category", category);
			item.put("question", query);
			item.put("answerable", answerableQuestion);
			item.set("expectedDocumentIds", objectMapper.valueToTree(expectedDocumentIds));
			item.set("retrievalCandidates",
					candidates(candidates, logicalDocumentIds));
			item.set("gatedEvidence", evidence(gated, logicalDocumentIds));
			item.put("candidateAnyHit", pre.anyHit());
			item.put("candidateAllEvidence", pre.allEvidence());
			item.put("candidateMrrContribution", pre.reciprocalRank());
			item.put("gatedAnyHit", post.anyHit());
			item.put("gatedAllEvidence", post.allEvidence());
			item.put("gatedMrrContribution", post.reciprocalRank());

			System.out.printf(
					"RAG_EVAL question=%s category=%s pre_rank=%s post_rank=%s top_doc=%s "
							+ "top_score=%.6f gated=%d%n",
					id, category, rankLabel(preRank), rankLabel(postRank), topDocument, topScore,
					gated.size());
		}

		System.out.printf(
				"RAG_EVAL_SUMMARY total=40 answerable=%d no_answer=%d pre_hit5=%d/%d "
						+ "post_hit5=%d/%d pre_mrr5=%.6f post_mrr5=%.6f "
						+ "no_answer_evidence_empty=%d/%d answerable_with_extra_evidence=%d "
						+ "extra_evidence_items=%d%n",
				answerable, noAnswer, preHits, answerable, postHits, answerable,
				preReciprocalRank / answerable, postReciprocalRank / answerable,
				noAnswerRefusals, noAnswer, answerableWithExtraEvidence, extraEvidenceItems);
		ObjectNode summary = report.putObject("summary");
		summary.put("answerable", answerable);
		summary.put("noAnswer", noAnswer);
		summary.put("candidateAnyHitAt5Numerator", preAnyHits);
		summary.put("candidateAllEvidenceAt5Numerator", preHits);
		summary.put("candidateMrrAt5", preReciprocalRank / answerable);
		summary.put("gatedAnyHitAt5Numerator", postAnyHits);
		summary.put("gatedAllEvidenceAt5Numerator", postHits);
		summary.put("gatedMrrAt5", postReciprocalRank / answerable);
		summary.put("noAnswerEvidenceEmptyNumerator", noAnswerRefusals);
		writeEvaluationReport("observed.json", report);
		System.out.println("RAG_EVAL_MISSES " + (misses.isEmpty() ? "none" : String.join(",", misses)));

		assertThat(answerable).isEqualTo(32);
		assertThat(noAnswer).isEqualTo(8);
		assertThat(documentIds).hasSize(10);
		assertThat((double) postHits / answerable).isGreaterThanOrEqualTo(0.90);

		completeGroundedWorkflow(knowledgeBaseId, "q01",
				"How long do standard returns take?", documentIds.get("refund"));
		UUID emptyKnowledgeBaseId = knowledge.create(accountId,
				"F-17 empty evidence refusal").id();
		completeNoAnswerWorkflow(emptyKnowledgeBaseId,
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
		int postAnyHits = 0;
		int preHits = 0;
		int preAnyHits = 0;
		int noAnswerRefusals = 0;
		double preReciprocalRank = 0;
		double postReciprocalRank = 0;
		Map<UUID, String> logicalDocumentIds = new LinkedHashMap<>();
		documentIds.forEach((logicalId, documentId) -> logicalDocumentIds.put(documentId, logicalId));
		ObjectNode report = evaluationReport("calibration", dataset);
		ArrayNode questionResults = report.putArray("questions");
		for (JsonNode question : dataset.path("questions")) {
			String query = question.path("question").asText();
			boolean answerableQuestion = question.path("answerable").asBoolean();
			List<KnowledgeSearchHit> candidates = search.search(accountId, knowledgeBaseId,
					new KnowledgeSearchRequest(query, TOP_K), RETRIEVAL_TIMEOUT);
			List<RagEvidence> gated = retriever.retrieve(accountId, knowledgeBaseId, query,
					TOP_K, RETRIEVAL_TIMEOUT);
			Set<UUID> expectedDocumentIds = answerableQuestion
					? Set.of(documentIds.get(question.path("expectedDocumentId").asText()))
					: Set.of();
			RagRetrievalMetrics.Result pre = RagRetrievalMetrics.calculate(
					candidates.stream().map(KnowledgeSearchHit::documentId).toList(),
					expectedDocumentIds);
			RagRetrievalMetrics.Result post = RagRetrievalMetrics.calculate(
					gated.stream().map(RagEvidence::documentId).toList(), expectedDocumentIds);
			String topDocument = candidates.isEmpty() ? "none"
					: logicalDocumentIds.getOrDefault(candidates.getFirst().documentId(), "unknown");
			double topScore = candidates.isEmpty() ? 0 : candidates.getFirst().score();
			if (answerableQuestion) {
				answerable++;
				if (pre.anyHit()) {
					preAnyHits++;
				}
				if (pre.allEvidence()) {
					preHits++;
					preReciprocalRank += pre.reciprocalRank();
				}
				if (post.anyHit()) {
					postAnyHits++;
				}
				if (post.allEvidence()) {
					postHits++;
					postReciprocalRank += post.reciprocalRank();
				}
				System.out.printf(
						"RAG_GATE_CALIBRATION question=%s post_rank=%s gated=%d "
								+ "top_doc=%s top_score=%.6f%n",
						question.path("id").asText(),
						rankLabel(post.firstExpectedRank()), gated.size(),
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
			ObjectNode item = questionResults.addObject();
			item.put("id", question.path("id").asText());
			item.put("category", question.path("category").asText());
			item.put("question", query);
			item.put("answerable", answerableQuestion);
			item.set("expectedDocumentIds", objectMapper.valueToTree(expectedDocumentIds));
			item.set("retrievalCandidates", candidates(candidates, logicalDocumentIds));
			item.set("gatedEvidence", evidence(gated, logicalDocumentIds));
			item.put("candidateAnyHit", pre.anyHit());
			item.put("candidateAllEvidence", pre.allEvidence());
			item.put("candidateMrrContribution", pre.reciprocalRank());
			item.put("gatedAnyHit", post.anyHit());
			item.put("gatedAllEvidence", post.allEvidence());
			item.put("gatedMrrContribution", post.reciprocalRank());
		}
		System.out.printf(
				"RAG_GATE_CALIBRATION_SUMMARY answerable_hit5=%d/%d no_answer_evidence_empty=%d/%d%n",
				postHits, answerable, noAnswerRefusals, noAnswer);
		ObjectNode summary = report.putObject("summary");
		summary.put("answerable", answerable);
		summary.put("noAnswer", noAnswer);
		summary.put("candidateAnyHitAt5Numerator", preAnyHits);
		summary.put("candidateAllEvidenceAt5Numerator", preHits);
		summary.put("candidateMrrAt5", preReciprocalRank / answerable);
		summary.put("gatedAnyHitAt5Numerator", postAnyHits);
		summary.put("gatedAllEvidenceAt5Numerator", postHits);
		summary.put("gatedMrrAt5", postReciprocalRank / answerable);
		summary.put("noAnswerEvidenceEmptyNumerator", noAnswerRefusals);
		writeEvaluationReport("calibration.json", report);
		assertThat(postHits).isEqualTo(answerable);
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

	private ObjectNode evaluationReport(String datasetName, JsonNode dataset) {
		ObjectNode report = objectMapper.createObjectNode();
		report.put("schemaVersion", 1);
		report.put("dataset", datasetName);
		report.put("status", "REAL_LOCAL_EMBEDDING_STUB_GENERATION");
		report.put("retrieval", "REAL_OLLAMA");
		report.put("generation", "STUB");
		report.put("topK", TOP_K);
		report.set("datasetMetadata", dataset.path("version"));
		return report;
	}

	private ArrayNode candidates(List<KnowledgeSearchHit> candidates,
			Map<UUID, String> logicalDocumentIds) {
		ArrayNode result = objectMapper.createArrayNode();
		for (int index = 0; index < candidates.size(); index++) {
			KnowledgeSearchHit hit = candidates.get(index);
			ObjectNode item = result.addObject();
			item.put("rank", index + 1);
			item.put("documentId", hit.documentId().toString());
			item.put("logicalDocumentId",
					logicalDocumentIds.getOrDefault(hit.documentId(), "unknown"));
			item.put("versionId", hit.versionId().toString());
			item.put("chunkId", hit.chunkId().toString());
			item.put("filename", hit.filename());
			item.put("score", hit.score());
			item.put("startOffset", hit.startOffset());
			item.put("endOffset", hit.endOffset());
		}
		return result;
	}

	private ArrayNode evidence(List<RagEvidence> evidence,
			Map<UUID, String> logicalDocumentIds) {
		ArrayNode result = objectMapper.createArrayNode();
		for (int index = 0; index < evidence.size(); index++) {
			RagEvidence item = evidence.get(index);
			ObjectNode node = result.addObject();
			node.put("rank", index + 1);
			node.put("documentId", item.documentId().toString());
			node.put("logicalDocumentId",
					logicalDocumentIds.getOrDefault(item.documentId(), "unknown"));
			node.put("versionId", item.versionId().toString());
			node.put("chunkId", item.chunkId().toString());
			node.put("filename", item.filename());
			node.put("score", item.score());
			node.put("startOffset", item.startOffset());
			node.put("endOffset", item.endOffset());
			node.put("text", item.text());
		}
		return result;
	}

	private void writeEvaluationReport(String filename, ObjectNode report) throws Exception {
		String directory = System.getenv("RAGENT_LOCAL_RAG_EVAL_REPORT_DIR");
		if (directory == null || directory.isBlank()) {
			return;
		}
		Path path = Path.of(directory).resolve(filename);
		Files.createDirectories(path.getParent());
		Files.writeString(path, objectMapper.writerWithDefaultPrettyPrinter()
			.writeValueAsString(report), StandardCharsets.UTF_8);
		System.out.println("RAG_LOCAL_EVAL_REPORT=" + path);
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
