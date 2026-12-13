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
import java.nio.file.StandardOpenOption;
import java.sql.Timestamp;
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
import dev.ragent.next.chat.ChatStatusView;
import dev.ragent.next.chat.ProductAuthorizationService;
import dev.ragent.next.chat.RagEvidence;
import dev.ragent.next.chat.RagRetriever;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariables;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@EnabledIfEnvironmentVariables({
		@EnabledIfEnvironmentVariable(named = "RAGENT_FINAL_RAG_EVAL_ENABLED", matches = "true"),
		@EnabledIfEnvironmentVariable(named = "RAGENT_OLLAMA_EVAL_URL", matches = ".+"),
		@EnabledIfEnvironmentVariable(named = "RAGENT_FINAL_RAG_EVAL_MODE", matches = "LIVE")
})
@Timeout(1800)
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class FinalRagEvaluationAcceptanceTests {

	private static final String PASSWORD = "synthetic-f17-final-password";
	private static final Duration RETRIEVAL_TIMEOUT = Duration.ofSeconds(30);
	private static final int TOP_K = 5;
	private static final int MAX_CALLS = 48;
	private static final BigDecimal MAX_COST_USD = new BigDecimal("0.75");
	private static final String API_KEY_FILE = "/run/secrets/ragent-next-key";
	private static final String MODEL = "qwen3-embedding:0.6b";
	private static final String DIGEST =
			"ac6da0dfba84a81fdbfbaf330198c33cd77c4cdfc53e8bc50eb581914a15621d";

	@Autowired
	private KnowledgeSearchService search;

	@Autowired
	private RagRetriever retriever;

	@Autowired
	private ProductAuthorizationService authorization;

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private PasswordEncoder passwordEncoder;

	@Autowired
	private KnowledgeService knowledge;

	private boolean reportCreated;

	@DynamicPropertySource
	static void finalRagProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url",
				() -> requiredEnvironment("RAGENT_TEST_DB_URL"));
		registry.add("spring.datasource.username",
				() -> environmentOrDefault("RAGENT_TEST_DB_USER", "ragent"));
		registry.add("spring.datasource.password",
				() -> environmentOrDefault("RAGENT_TEST_DB_PASSWORD", "ragent"));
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
		registry.add("app.chat.live.api-key-file", () -> API_KEY_FILE);
		registry.add("app.chat.live.connect-timeout", () -> "5s");
		registry.add("app.chat.live.response-timeout", () -> "120s");
	}

	@Test
	void executesTheSealedFinalSetOnceAndWritesTheResult() throws Exception {
		JsonNode dataset = loadFinalDataset();
		Instant startedAt = Instant.now();
		assertThat(requiredEnvironment("RAGENT_FINAL_RAG_EVAL_CANDIDATE_SHA"))
			.matches("[0-9a-f]{40}");
		assertThat(requiredEnvironment("RAGENT_FINAL_RAG_EVAL_CANDIDATE_TREE"))
			.matches("[0-9a-f]{40}");
		assertThat(jdbc.sql("""
				select count(*) from account where username = 'knowledge-f17-final-eval'
				""")
			.query(Long.class)
			.single()).isZero();
		Path reportPath = newReportPath();
		ChatStatusView initialStatus = assertLiveGrantReady();
		assertExecutedSourceIdentity();
		UUID accountId = createFinalAccount();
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
		ObjectNode report = objectMapper.createObjectNode();

		UUID conversationId = null;
		int questionIndex = 0;
		for (JsonNode question : dataset.path("questions")) {
			if (questionIndex % 20 == 0) {
				conversationId = createRagConversation(login, csrf, knowledgeBaseId);
			}
			questionIndex++;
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
			RagRetrievalMetrics.Result candidateMetrics = RagRetrievalMetrics.calculate(
					candidates.stream().map(KnowledgeSearchHit::documentId).toList(),
					expectedDocumentIds);
			RagRetrievalMetrics.Result gatedMetrics = RagRetrievalMetrics.calculate(
					gated.stream().map(RagEvidence::documentId).toList(),
					expectedDocumentIds);
			if (answerable) {
				if (candidateMetrics.allEvidence()) {
					retrievalHits++;
				}
				reciprocalRank += candidateMetrics.reciprocalRank();
			}

			UUID runId = UUID.randomUUID();
			long started = System.nanoTime();
			StreamResult stream;
			try {
				stream = stream(login, csrf, conversationId, runId, query);
			}
			catch (Throwable exception) {
				CostRecord failedCost = cost(runId);
				ObjectNode failedItem = detail.addObject();
				failedItem.put("id", questionId);
				failedItem.put("errorType", exception.getClass().getSimpleName());
				failedItem.put("calls", failedCost.calls());
				failedItem.put("actualCostUsd", failedCost.actualCostUsd());
				failedItem.put("unknownReservedCostUsd", failedCost.unknownReservedCostUsd());
				failedItem.put("unknownReservations", failedCost.unknownReservations());
				populateReport(report, initialStatus, accountId, dataset, results, detail, retrievalHits,
						reciprocalRank, startedAt, "FAIL_ABORTED");
				writeReport(reportPath, report);
				if (exception instanceof Error error) {
					throw error;
				}
				throw (Exception) exception;
			}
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
			item.set("retrievalCandidates",
					candidateEvidence(candidates, logicalDocumentIds));
			item.set("gatedEvidenceDetails",
					gatedEvidence(gated, logicalDocumentIds));
			item.put("candidateAnyHit", candidateMetrics.anyHit());
			item.put("candidateAllEvidence", candidateMetrics.allEvidence());
			item.put("candidateMrrContribution", candidateMetrics.reciprocalRank());
			item.put("gatedAnyHit", gatedMetrics.anyHit());
			item.put("gatedAllEvidence", gatedMetrics.allEvidence());
			item.put("gatedMrrContribution", gatedMetrics.reciprocalRank());
			item.put("calls", cost.calls());
			item.put("actualCostUsd", cost.actualCostUsd());
			item.put("unknownReservedCostUsd", cost.unknownReservedCostUsd());
			item.put("unknownReservations", cost.unknownReservations());
			item.put("latencyMs", latencyMs);
			item.set("citedDocumentIds", objectMapper.valueToTree(citedLogicalIds));
			populateReport(report, initialStatus, accountId, dataset, results, detail, retrievalHits,
					reciprocalRank, startedAt, "IN_PROGRESS");
			writeReport(reportPath, report);
		}

		FinalRagEvaluationScorer.Summary summary =
				FinalRagEvaluationScorer.summarize(results);
		populateReport(report, initialStatus, accountId, dataset, results, detail, retrievalHits,
				reciprocalRank, startedAt, summaryStatus(summary, retrievalHits,
						dataset.path("questions").size()));
		writeReport(reportPath, report);

		assertThat(report.path("status").asText()).isEqualTo("AUTOMATED_PASS");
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
		return passes ? "AUTOMATED_PASS" : "FAIL";
	}

	private ChatStatusView assertLiveGrantReady() {
		ChatStatusView status = authorization.status();
		assertThat(status.mode()).isEqualTo("LIVE");
		assertThat(status.externalProviderTransmission()).isTrue();
		assertThat(status.authorizationState()).isEqualTo("ACTIVE");
		assertThat(status.provider()).isEqualTo("api.deepseek.com");
		assertThat(status.model()).isEqualTo("deepseek-flash");
		assertThat(status.deadlineMs()).isEqualTo(120_000L);
		assertThat(status.maxInputTokensPerCall()).isEqualTo(32_768L);
		assertThat(status.maxOutputTokensPerCall()).isEqualTo(4_096L);
		assertThat(status.maxCalls()).isNotNull();
		assertThat(status.maxCalls() - status.usedCalls()).isGreaterThanOrEqualTo(32);
		assertThat(status.availableUsd()).isNotNull().isPositive();
		assertThat(status.availableUsd()).isGreaterThanOrEqualTo(new BigDecimal("0.4718592"));
		// MAX_CALLS and MAX_COST_USD cap this experiment, not the shared global grant.
		assertThat(status.unknownReservations()).isZero();
		assertThat(status.unreleasedReservationUsd()).isNotNull().isZero();
		String grantKey = requiredEnvironment("RAGENT_FINAL_RAG_EVAL_GRANT_KEY");
		assertThat(jdbc.sql("""
				select rag_allowed from live_grant where grant_key = :grantKey
				""")
			.param("grantKey", grantKey)
			.query(Boolean.class)
			.single()).isTrue();
		assertThat(jdbc.sql("select state from product_budget_guard where id = 1")
			.query(String.class)
			.single()).isEqualTo("NORMAL");
		assertThat(jdbc.sql("""
				select count(*) from model_attempt a
				join live_grant g on g.id = a.grant_id
				where g.environment = 'PRODUCT' and a.anomaly_state = 'UNRESOLVED'
				""")
			.query(Long.class)
			.single()).isZero();
		return status;
	}

	private void assertExecutedSourceIdentity() {
		Path identityPath = Path.of("/workspace/source-identity");
		assertThat(identityPath).isRegularFile();
		try {
			List<String> identity = Files.readAllLines(identityPath, StandardCharsets.US_ASCII);
			assertThat(identity).hasSize(2);
			assertThat(identity.get(0)).isEqualTo(
					requiredEnvironment("RAGENT_FINAL_RAG_EVAL_CANDIDATE_SHA"));
			assertThat(identity.get(1)).isEqualTo(
					requiredEnvironment("RAGENT_FINAL_RAG_EVAL_CANDIDATE_TREE"));
		}
		catch (java.io.IOException exception) {
			throw new IllegalStateException("Unable to read executed source identity", exception);
		}
	}

	private void populateReport(ObjectNode report, ChatStatusView initialStatus, UUID accountId,
			JsonNode dataset, List<FinalRagEvaluationScorer.QuestionResult> results,
			ArrayNode detail, int retrievalHits, double reciprocalRank, Instant startedAt,
			String status) {
		FinalRagEvaluationScorer.Summary summary =
				FinalRagEvaluationScorer.summarize(results);
		CostRecord accounted = accountCost(accountId);
		report.put("status", status);
		report.put("manualFactReview", "REQUIRED");
		report.put("mode", "LIVE");
		report.put("datasetSha256", FinalRagEvaluationDatasetTests.FINAL_SHA256);
		report.put("candidateSha",
				requiredEnvironment("RAGENT_FINAL_RAG_EVAL_CANDIDATE_SHA"));
		report.put("startUsedCalls", initialStatus.usedCalls());
		report.put("startSettledCostUsd", initialStatus.estimatedSettledUsd());
		report.put("startReservedCostUsd", initialStatus.unreleasedReservationUsd());
		report.put("startUnknownReservations", initialStatus.unknownReservations());
		report.put("remainingCallsBeforeRun",
				initialStatus.maxCalls() - initialStatus.usedCalls());
		report.put("remainingBudgetBeforeRunUsd", initialStatus.availableUsd());
		report.put("completed", results.size());
		report.put("total", dataset.path("questions").size());
		report.put("answerable", summary.answerable());
		report.put("answerCorrect", summary.answerCorrect());
		report.put("answerAccuracy", summary.answerAccuracy());
		report.put("noAnswer", summary.noAnswer());
		report.put("refusals", summary.refusals());
		report.put("refusalRate", summary.refusalRate());
		report.put("citationSupported", summary.citationSupported());
		report.put("citationSupportRate", summary.citationSupportRate());
		report.put("hitAt5", summary.answerable() == 0 ? 0
				: (double) retrievalHits / summary.answerable());
		report.put("mrrAt5", summary.answerable() == 0 ? 0
				: reciprocalRank / summary.answerable());
		int candidateAnyHits = 0;
		int candidateAllEvidence = 0;
		int gatedAnyHits = 0;
		int gatedAllEvidence = 0;
		double candidateReciprocalRank = 0;
		double gatedReciprocalRank = 0;
		for (JsonNode item : detail) {
			if (!item.path("answerable").asBoolean()) {
				continue;
			}
			if (item.path("candidateAnyHit").asBoolean()) {
				candidateAnyHits++;
			}
			if (item.path("candidateAllEvidence").asBoolean()) {
				candidateAllEvidence++;
			}
			if (item.path("gatedAnyHit").asBoolean()) {
				gatedAnyHits++;
			}
			if (item.path("gatedAllEvidence").asBoolean()) {
				gatedAllEvidence++;
			}
			candidateReciprocalRank += item.path("candidateMrrContribution").asDouble();
			gatedReciprocalRank += item.path("gatedMrrContribution").asDouble();
		}
		report.put("candidateAnyHitAt5Numerator", candidateAnyHits);
		report.put("candidateAllEvidenceAt5Numerator", candidateAllEvidence);
		report.put("candidateMrrAt5", summary.answerable() == 0
				? 0 : candidateReciprocalRank / summary.answerable());
		report.put("gatedAnyHitAt5Numerator", gatedAnyHits);
		report.put("gatedAllEvidenceAt5Numerator", gatedAllEvidence);
		report.put("gatedMrrAt5", summary.answerable() == 0
				? 0 : gatedReciprocalRank / summary.answerable());
		report.put("actualCalls", accounted.calls());
		report.put("actualCostUsd", accounted.actualCostUsd());
		report.put("unknownReservedCostUsd", accounted.unknownReservedCostUsd());
		report.put("unknownReservations", accounted.unknownReservations());
		report.put("committedCostUsd",
				accounted.actualCostUsd().add(accounted.unknownReservedCostUsd()));
		report.put("elapsedMs", Duration.between(startedAt, Instant.now()).toMillis());
		report.set("results", detail);
	}

	private void writeReport(Path reportPath, ObjectNode report) throws Exception {
		if (reportPath.getParent() != null) {
			Files.createDirectories(reportPath.getParent());
		}
		String payload = objectMapper.writerWithDefaultPrettyPrinter()
			.writeValueAsString(report);
		if (reportCreated) {
			Files.writeString(reportPath, payload, StandardCharsets.UTF_8,
					StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
		}
		else {
			Files.writeString(reportPath, payload, StandardCharsets.UTF_8,
					StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW);
			reportCreated = true;
		}
		System.out.println("RAG_FINAL_EVAL_REPORT=" + reportPath.toAbsolutePath());
	}

	private Path newReportPath() {
		Path reportPath = Path.of(requiredEnvironment("RAGENT_FINAL_RAG_EVAL_REPORT"));
		assertThat(reportPath).doesNotExist();
		return reportPath;
	}

	private UUID createFinalAccount() {
		UUID id = UUID.randomUUID();
		Instant now = Instant.now();
		jdbc.sql("""
				insert into account
					(id, username, password_hash, enabled, session_version, created_at, updated_at)
				values (:id, :username, :hash, true, 0, :now, :now)
				""")
			.param("id", id)
			.param("username", "knowledge-f17-final-eval")
			.param("hash", passwordEncoder.encode(PASSWORD))
			.param("now", Timestamp.from(now))
			.update();
		return id;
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

	private CostRecord accountCost(UUID accountId) {
		return jdbc.sql("""
				select count(*) as calls,
					coalesce(sum(case when cost_state = 'KNOWN' then actual_cost_usd else 0 end), 0)
						as actual_cost,
					coalesce(sum(case when cost_state = 'UNKNOWN' then reserved_cost_usd else 0 end), 0)
						as unknown_reserved_cost,
					count(*) filter (where usage_state = 'UNKNOWN') as unknown_reservations
				from model_attempt
				where run_id in (select id from chat_run where account_id = :accountId)
				""")
			.param("accountId", accountId)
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
			byte[] bytes = input.readAllBytes();
			FinalRagEvaluationDatasetTests.validateSealedDataset(objectMapper, bytes);
			return objectMapper.readTree(bytes);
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

	private ArrayNode candidateEvidence(List<KnowledgeSearchHit> candidates,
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

	private ArrayNode gatedEvidence(List<RagEvidence> evidence,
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

	private static String environmentOrDefault(String name, String fallback) {
		String value = System.getenv(name);
		return value == null || value.isBlank() ? fallback : value;
	}

	private record StreamResult(String answer, List<UUID> citedDocumentIds, JsonNode done) {
	}

	private record CostRecord(long calls, BigDecimal actualCostUsd,
			BigDecimal unknownReservedCostUsd, long unknownReservations) {
	}
}
