package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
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
		@EnabledIfEnvironmentVariable(named = "RAGENT_FINAL_RAG_EVAL_ENABLED", matches = "true"),
		@EnabledIfEnvironmentVariable(named = "RAGENT_OLLAMA_EVAL_URL", matches = ".+"),
		@EnabledIfEnvironmentVariable(named = "RAGENT_FINAL_RAG_EVAL_MODE", matches = "LIVE")
})
@Timeout(1800)
class FinalRagEvaluationAcceptanceTests extends KnowledgeIntegrationTest {

	private static final Duration RETRIEVAL_TIMEOUT = Duration.ofSeconds(30);
	private static final int TOP_K = 5;
	private static final int MAX_CALLS = 48;
	private static final BigDecimal MAX_COST_USD = new BigDecimal("0.75");
	private static final String MODEL = "qwen3-embedding:0.6b";
	private static final String DIGEST =
			"ac6da0dfba84a81fdbfbaf330198c33cd77c4cdfc53e8bc50eb581914a15621d";

	@Autowired
	private KnowledgeSearchService search;

	@Autowired
	private RagRetriever retriever;

	@DynamicPropertySource
	static void finalRagProperties(DynamicPropertyRegistry registry) {
		String ollamaUrl = requiredEnvironment("RAGENT_OLLAMA_EVAL_URL");
		registry.add("app.knowledge.embedding.mode", () -> "ollama");
		registry.add("app.knowledge.embedding.base-url", () -> ollamaUrl);
		registry.add("app.knowledge.embedding.model", () -> MODEL);
		registry.add("app.knowledge.embedding.model-digest", () -> DIGEST);
		registry.add("app.knowledge.embedding.dimension", () -> 1024);
		registry.add("app.knowledge.embedding.timeout", () -> "30s");
		registry.add("app.knowledge.embedding.batch-size", () -> 4);
		registry.add("app.chat.mode", () -> "live");
		registry.add("app.chat.deadline", () -> "120s");
		registry.add("app.chat.emission-timeout", () -> "125s");
		registry.add("app.chat.ui.stream-timeout", () -> "130s");
		registry.add("app.chat.max-concurrent", () -> 1);
		registry.add("spring.mvc.async.request-timeout", () -> "125s");
		registry.add("app.chat.live.egress-mode", () -> "compose-restricted-tls");
		registry.add("app.chat.live.grant-key",
				() -> requiredEnvironment("RAGENT_FINAL_RAG_EVAL_GRANT_KEY"));
		registry.add("app.chat.live.api-key-file",
				() -> requiredEnvironment("RAGENT_FINAL_RAG_EVAL_API_KEY_FILE"));
		registry.add("app.chat.live.connect-timeout", () -> "5s");
		registry.add("app.chat.live.response-timeout", () -> "120s");
	}

	@Test
	void executesTheSealedFinalSetOnceAndWritesTheResult() throws Exception {
		JsonNode dataset = loadFinalDataset();
		Instant startedAt = Instant.now();
		UUID accountId = createAccount("knowledge-f17-final-eval");
		UUID knowledgeBaseId = knowledge.create(accountId, "F-17 sealed final evaluation").id();
		Map<String, UUID> documentIds = new LinkedHashMap<>();
		Map<UUID, String> logicalDocumentIds = new LinkedHashMap<>();

		for (JsonNode document : dataset.path("documents")) {
			DocumentView uploaded = knowledge.upload(accountId, knowledgeBaseId,
					document.path("filename").asText(),
					document.path("text").asText().getBytes(StandardCharsets.UTF_8));
			awaitReady(accountId, knowledgeBaseId, uploaded.id());
			documentIds.put(document.path("id").asText(), uploaded.id());
			logicalDocumentIds.put(uploaded.id(), document.path("id").asText());
		}

		KnowledgeTestSupport.LoginResult login = KnowledgeTestSupport.login(mockMvc,
				objectMapper, "knowledge-f17-final-eval", PASSWORD);
		KnowledgeTestSupport.CsrfProof csrf = KnowledgeTestSupport.nonce(mockMvc,
				objectMapper, login.session());
		List<FinalRagEvaluationScorer.QuestionResult> results = new ArrayList<>();
		ArrayNode detail = objectMapper.createArrayNode();
		int retrievalHits = 0;
		double reciprocalRank = 0;

		for (JsonNode question : dataset.path("questions")) {
			String questionId = question.path("id").asText();
			String query = question.path("question").asText();
			boolean answerable = question.path("answerable").asBoolean();
			Set<UUID> expectedDocumentIds = new java.util.HashSet<>();
			for (JsonNode documentId : question.path("expectedCitationDocumentIds")) {
				expectedDocumentIds.add(documentIds.get(documentId.asText()));
			}
			List<KnowledgeSearchHit> candidates = search.search(accountId, knowledgeBaseId,
					new KnowledgeSearchRequest(query, TOP_K), RETRIEVAL_TIMEOUT);
			List<RagEvidence> gated = retriever.retrieve(accountId, knowledgeBaseId, query,
					TOP_K, RETRIEVAL_TIMEOUT);
			if (answerable) {
				Set<UUID> retrieved = new java.util.HashSet<>();
				candidates.stream().map(KnowledgeSearchHit::documentId)
					.forEach(retrieved::add);
				if (retrieved.containsAll(expectedDocumentIds)) {
					retrievalHits++;
				}
				int rank = firstExpectedRank(candidates, expectedDocumentIds);
				if (rank > 0) {
					reciprocalRank += 1.0 / rank;
				}
			}

			UUID conversationId = createRagConversation(login, csrf, knowledgeBaseId);
			UUID runId = UUID.randomUUID();
			long started = System.nanoTime();
			StreamResult stream = stream(login, csrf, conversationId, runId, query);
			long latencyMs = Duration.ofNanos(System.nanoTime() - started).toMillis();
			CostRecord cost = cost(runId);

			boolean refused = FinalRagEvaluationScorer.refused(stream.answer());
			boolean answerCorrect = FinalRagEvaluationScorer.answerCorrect(question,
					stream.answer());
			List<String> citedLogicalIds = stream.citedDocumentIds().stream()
				.map(documentId -> logicalDocumentIds.getOrDefault(documentId, "unknown"))
				.toList();
			boolean citationSupported = FinalRagEvaluationScorer.citationSupported(question,
					citedLogicalIds);

			results.add(new FinalRagEvaluationScorer.QuestionResult(questionId, answerable,
					answerCorrect, refused, citationSupported, cost.calls(),
					cost.actualCostUsd(), cost.unknownReservedCostUsd(),
					cost.unknownReservations(), latencyMs));
			ObjectNode item = detail.addObject();
			item.put("id", questionId);
			item.put("answerable", answerable);
			item.put("answerCorrect", answerCorrect);
			item.put("refused", refused);
			item.put("citationSupported", citationSupported);
			item.put("gatedEvidence", gated.size());
			item.put("calls", cost.calls());
			item.put("actualCostUsd", cost.actualCostUsd());
			item.put("unknownReservedCostUsd", cost.unknownReservedCostUsd());
			item.put("unknownReservations", cost.unknownReservations());
			item.put("latencyMs", latencyMs);
			item.set("citedDocumentIds", objectMapper.valueToTree(citedLogicalIds));
		}

		FinalRagEvaluationScorer.Summary summary =
				FinalRagEvaluationScorer.summarize(results);
		long elapsedMs = Duration.between(startedAt, Instant.now()).toMillis();
		ObjectNode report = objectMapper.createObjectNode();
		report.put("status", "PASS".equals(summaryStatus(summary, retrievalHits,
				dataset.path("questions").size())) ? "PASS" : "FAIL");
		report.put("mode", "LIVE");
		report.put("datasetSha256", FinalRagEvaluationDatasetTests.FINAL_SHA256);
		report.put("candidateSha", System.getenv().getOrDefault("GITHUB_SHA", "LOCAL_CHECKOUT"));
		report.put("total", summary.total());
		report.put("answerable", summary.answerable());
		report.put("answerCorrect", summary.answerCorrect());
		report.put("answerAccuracy", summary.answerAccuracy());
		report.put("noAnswer", summary.noAnswer());
		report.put("refusals", summary.refusals());
		report.put("refusalRate", summary.refusalRate());
		report.put("citationSupported", summary.citationSupported());
		report.put("citationSupportRate", summary.citationSupportRate());
		report.put("hitAt5", (double) retrievalHits / summary.answerable());
		report.put("mrrAt5", reciprocalRank / summary.answerable());
		report.put("actualCalls", summary.calls());
		report.put("actualCostUsd", summary.actualCostUsd());
		report.put("unknownReservedCostUsd", summary.unknownReservedCostUsd());
		report.put("unknownReservations", summary.unknownReservations());
		report.put("committedCostUsd", summary.committedCostUsd());
		report.put("elapsedMs", elapsedMs);
		report.set("results", detail);
		writeReport(report);

		assertThat(report.path("status").asText()).isEqualTo("PASS");
		assertThat((double) retrievalHits / summary.answerable()).isGreaterThanOrEqualTo(0.90);
		assertThat(summary.answerAccuracy()).isGreaterThanOrEqualTo(0.85);
		assertThat(summary.refusalRate()).isGreaterThanOrEqualTo(0.90);
		assertThat(summary.citationSupported()).isEqualTo(summary.total());
		assertThat(summary.calls()).isLessThanOrEqualTo(MAX_CALLS);
		assertThat(summary.committedCostUsd()).isLessThanOrEqualTo(MAX_COST_USD);
		assertThat(summary.unknownReservations()).isZero();
	}

	private static String summaryStatus(FinalRagEvaluationScorer.Summary summary,
			int retrievalHits, int totalQuestions) {
		boolean passes = summary.total() == 40
				&& summary.answerable() == 32
				&& (double) retrievalHits / summary.answerable() >= 0.90
				&& summary.answerAccuracy() >= 0.85
				&& summary.refusalRate() >= 0.90
				&& summary.citationSupported() == totalQuestions
				&& summary.calls() <= MAX_CALLS
				&& summary.committedCostUsd().compareTo(MAX_COST_USD) <= 0
				&& summary.unknownReservations() == 0;
		return passes ? "PASS" : "FAIL";
	}

	private void writeReport(ObjectNode report) throws Exception {
		String configured = System.getenv("RAGENT_FINAL_RAG_EVAL_REPORT");
		Path reportPath = configured == null || configured.isBlank()
				? Path.of("target", "rag-final-eval", "report.json")
				: Path.of(configured);
		if (reportPath.getParent() != null) {
			Files.createDirectories(reportPath.getParent());
		}
		Files.writeString(reportPath, objectMapper.writerWithDefaultPrettyPrinter()
			.writeValueAsString(report), StandardCharsets.UTF_8);
		System.out.println("RAG_FINAL_EVAL_REPORT=" + reportPath.toAbsolutePath());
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

	private StreamResult stream(KnowledgeTestSupport.LoginResult login,
			KnowledgeTestSupport.CsrfProof csrf, UUID conversationId, UUID runId,
			String message) throws Exception {
		ChatRequest request = new ChatRequest(conversationId, runId, false, message, null,
				"LIVE", true, ChatPurpose.RAG.name(), null);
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
		result.getAsyncResult(TimeUnit.SECONDS.toMillis(125));
		MvcResult dispatched = mockMvc.perform(asyncDispatch(result))
			.andExpect(status().isOk())
			.andReturn();
		String body = dispatched.getResponse().getContentAsString(StandardCharsets.UTF_8);
		List<JsonNode> events = events(body);
		String answer = events.stream()
			.filter(event -> "chunk".equals(event.path("event").asText()))
			.map(event -> event.path("data").path("text").asText())
			.reduce("", String::concat);
		JsonNode done = events.stream()
			.filter(event -> "done".equals(event.path("event").asText()))
			.map(event -> event.path("data"))
			.findFirst()
			.orElseThrow(() -> new AssertionError("RAG stream did not complete: " + body));
		List<UUID> citedDocumentIds = new ArrayList<>();
		for (JsonNode citation : done.path("citations")) {
			citedDocumentIds.add(UUID.fromString(citation.path("documentId").asText()));
		}
		return new StreamResult(answer, List.copyOf(citedDocumentIds), done);
	}

	private CostRecord cost(UUID runId) {
		return jdbc.sql("""
				select count(*) as calls,
					coalesce(sum(case when cost_state = 'KNOWN' then actual_cost_usd else 0 end), 0)
						as actual_cost,
					coalesce(sum(case when cost_state = 'UNKNOWN' then reserved_cost_usd else 0 end), 0)
						as unknown_reserved_cost,
					count(*) filter (where usage_state = 'UNKNOWN') as unknown_reservations
				from model_attempt
				where run_id = :runId
				""")
			.param("runId", runId)
			.query((rs, row) -> new CostRecord(rs.getLong("calls"),
					rs.getBigDecimal("actual_cost"),
					rs.getBigDecimal("unknown_reserved_cost"),
					rs.getLong("unknown_reservations")))
			.single();
	}

	private JsonNode loadFinalDataset() throws Exception {
		try (InputStream input = getClass().getResourceAsStream(
				FinalRagEvaluationDatasetTests.FINAL_RESOURCE)) {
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
				throw new AssertionError("Knowledge document failed during final ingestion: "
						+ document.failureCode());
			}
			Thread.sleep(50);
		}
		throw new AssertionError("Knowledge document did not become READY within 120 seconds");
	}

	private static int firstExpectedRank(List<KnowledgeSearchHit> candidates,
			Set<UUID> expectedDocumentIds) {
		for (int index = 0; index < candidates.size(); index++) {
			if (expectedDocumentIds.contains(candidates.get(index).documentId())) {
				return index + 1;
			}
		}
		return 0;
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

	private static String requiredEnvironment(String name) {
		String value = System.getenv(name);
		if (value == null || value.isBlank()) {
			throw new IllegalStateException(name + " is required");
		}
		return value;
	}

	private record StreamResult(String answer, List<UUID> citedDocumentIds, JsonNode done) {
	}

	private record CostRecord(long calls, BigDecimal actualCostUsd,
			BigDecimal unknownReservedCostUsd, long unknownReservations) {
	}
}
