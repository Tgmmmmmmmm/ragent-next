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
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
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
		@EnabledIfEnvironmentVariable(named = "RAGENT_EXP0708_ENABLED", matches = "true"),
		@EnabledIfEnvironmentVariable(named = "RAGENT_EXP0708_MODE", matches = "LIVE"),
		@EnabledIfEnvironmentVariable(named = "RAGENT_OLLAMA_EVAL_URL", matches = ".+")
})
@Timeout(1800)
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(RagExp0708Tests.ExperimentConfiguration.class)
class RagExp0708Tests {

	private static final String PASSWORD = "synthetic-exp0708-password";
	private static final String API_KEY_FILE = "/run/secrets/ragent-next-key";
	private static final Duration RETRIEVAL_TIMEOUT = Duration.ofSeconds(30);
	private static final int TOP_K = 5;
	private static final int MAX_CALLS = 48;
	private static final BigDecimal MAX_COST_USD = new BigDecimal("0.75");
	private static final double EXP08_THRESHOLD = 0.5;
	private static final String MODEL = "qwen3-embedding:0.6b";
	private static final String DIGEST =
			"ac6da0dfba84a81fdbfbaf330198c33cd77c4cdfc53e8bc50eb581914a15621d";
	private static final List<String> RESOURCES = List.of(
			"/rag/eval/f17-gate-research-dev-v1.json",
			"/rag/eval/f17-exp0708-development-v1.json");
	private static final List<String> EXPECTED_DOCUMENTS = List.of(
			"trailcam", "parcel-express", "studio", "clinic", "tomato",
			"bike-hub", "parcel-north", "art-studio", "dental-clinic", "roofing", "orchard");

	@Autowired
	private KnowledgeSearchService search;

	@Autowired
	private KnowledgeService knowledge;

	@Autowired
	private ProductAuthorizationService authorization;

	@Autowired
	private ExperimentRetriever experimentRetriever;

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private PasswordEncoder passwordEncoder;

	@DynamicPropertySource
	static void experimentProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> requiredEnvironment("RAGENT_TEST_DB_URL"));
		registry.add("spring.datasource.username", () -> "ragent");
		registry.add("spring.datasource.password", () -> "ragent");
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
				() -> requiredEnvironment("RAGENT_EXP0708_GRANT_KEY"));
		registry.add("app.chat.live.api-key-file", () -> API_KEY_FILE);
		registry.add("app.chat.live.connect-timeout", () -> "5s");
		registry.add("app.chat.live.response-timeout", () -> "120s");
	}

	@Test
	void executesExp0708OnceAndRecordsBothStrategies() throws Exception {
		Path reportPath = Path.of(requiredEnvironment("RAGENT_EXP0708_REPORT"));
		assertThat(reportPath).doesNotExist();
		ChatStatusView initialStatus = assertGrantReady();

		UUID accountId = createAccount();
		NameMaps names = evaluateNames();
		UUID exp07KnowledgeBase = createKnowledgeBase(accountId, "EXP-07 all Top-5");
		UUID exp08KnowledgeBase = createKnowledgeBase(accountId, "EXP-08 score >= 0.5");
		DocumentMap exp07Documents = uploadAll(accountId, exp07KnowledgeBase);
		DocumentMap exp08Documents = uploadAll(accountId, exp08KnowledgeBase);
		experimentRetriever.configure(exp07KnowledgeBase, exp08KnowledgeBase);

		KnowledgeTestSupport.LoginResult login = KnowledgeTestSupport.login(mockMvc,
				objectMapper, names.username(), PASSWORD);
		KnowledgeTestSupport.CsrfProof csrf = KnowledgeTestSupport.nonce(mockMvc,
				objectMapper, login.session());
		List<Question> questions = questions();
		ObjectNode report = objectMapper.createObjectNode();
		report.put("status", "IN_PROGRESS");
		report.put("manualFactReview", "REQUIRED");
		report.put("candidateSha", "46c4a0d4bac457d1fb5a5a630f0905a90ec45a29");
		report.put("initialUsedCalls", initialStatus.usedCalls());
		report.put("initialAvailableCalls", initialStatus.maxCalls() - initialStatus.usedCalls());
		report.put("initialAvailableUsd", initialStatus.availableUsd());
		report.put("totalQuestionsPerStrategy", questions.size());
		report.put("maxCalls", MAX_CALLS);
		report.put("maxCostUsd", MAX_COST_USD);
		ArrayNode results = report.putArray("results");
		Path manualPath = reportPath.resolveSibling("manual-fact-review.json");
		assertThat(manualPath).doesNotExist();
		write(reportPath, report);
		writeManual(manualPath, results);

		try {
			for (Strategy strategy : List.of(
					new Strategy("EXP-07", exp07KnowledgeBase, exp07Documents, false),
					new Strategy("EXP-08", exp08KnowledgeBase, exp08Documents, true))) {
				UUID conversationId = createRagConversation(login, csrf, strategy.knowledgeBaseId());
				for (int index = 0; index < questions.size(); index++) {
					if (index > 0 && index % 12 == 0) {
						conversationId = createRagConversation(login, csrf,
								strategy.knowledgeBaseId());
					}
					Question question = questions.get(index);
					ObjectNode item = runQuestion(accountId, login, csrf, conversationId,
							strategy, question);
					results.add(item);
					populateSummary(report, results);
					write(reportPath, report);
					writeManual(manualPath, results);
				}
			}
			populateSummary(report, results);
			CostTotal total = accountCost(accountId);
			report.put("actualCalls", total.calls());
			report.put("actualCostUsd", total.actualCostUsd());
			report.put("unknownReservedCostUsd", total.unknownReservedCostUsd());
			report.put("unknownReservations", total.unknownReservations());
			report.put("status", "COMPLETED_AUTOMATED");
			write(reportPath, report);
			writeManual(manualPath, results);
			assertThat(total.calls()).isLessThanOrEqualTo(MAX_CALLS);
			assertThat(total.actualCostUsd()).isLessThanOrEqualTo(MAX_COST_USD);
			assertThat(total.unknownReservations()).isZero();
		}
		catch (Throwable exception) {
			populateSummary(report, results);
			CostTotal total = accountCost(accountId);
			report.put("actualCalls", total.calls());
			report.put("actualCostUsd", total.actualCostUsd());
			report.put("unknownReservedCostUsd", total.unknownReservedCostUsd());
			report.put("unknownReservations", total.unknownReservations());
			report.put("status", "FAIL_ABORTED");
			report.put("errorType", exception.getClass().getSimpleName());
			write(reportPath, report);
			writeManual(manualPath, results);
			throw exception;
		}
	}

	private ObjectNode runQuestion(UUID accountId, KnowledgeTestSupport.LoginResult login,
			KnowledgeTestSupport.CsrfProof csrf, UUID conversationId, Strategy strategy,
			Question question) throws Exception {
		List<KnowledgeSearchHit> candidates = search.search(accountId,
				strategy.knowledgeBaseId(), new KnowledgeSearchRequest(question.question(), TOP_K),
				RETRIEVAL_TIMEOUT);
		List<KnowledgeSearchHit> retained = strategy.threshold()
				? candidates.stream().filter(hit -> hit.score() >= EXP08_THRESHOLD).toList()
				: candidates;
		Set<UUID> expected = new HashSet<>();
		for (String logicalId : question.expectedDocumentIds()) {
			expected.add(strategy.documents().get(logicalId));
		}
		int rank = firstExpectedRank(retained, expected);

		long started = System.nanoTime();
		UUID runId = UUID.randomUUID();
		StreamResult stream = stream(login, csrf, conversationId, runId, question.question());
		long latencyMs = Duration.ofNanos(System.nanoTime() - started).toMillis();
		CostTotal cost = runCost(runId);
		List<RagEvidence> actualEvidence = experimentRetriever.evidence(
				strategy.knowledgeBaseId(), question.question());
		assertThat(actualEvidence.stream().map(RagEvidence::chunkId).toList())
			.isEqualTo(retained.stream().map(KnowledgeSearchHit::chunkId).toList());
		boolean refused = FinalRagEvaluationScorer.refused(stream.answer());
		String refusalType = refused
				? (cost.calls() == 0 ? "PROGRAM" : "MODEL") : "NONE";
		List<String> citedLogicalIds = stream.citedDocumentIds().stream()
			.map(strategy.documents()::inverse)
			.toList();
		boolean citationSupported = citationSupported(question, citedLogicalIds);

		ObjectNode item = objectMapper.createObjectNode();
		item.put("strategy", strategy.name());
		item.put("sourceDataset", question.sourceDataset());
		item.put("id", question.id());
		item.put("category", question.category());
		item.put("question", question.question());
		item.put("answerable", question.answerable());
		item.set("expectedDocumentIds", objectMapper.valueToTree(question.expectedDocumentIds()));
		item.set("expectedFacts", objectMapper.valueToTree(question.expectedFacts()));
		item.put("allEvidence", expected.stream().allMatch(expectedId ->
				retained.stream().anyMatch(hit -> hit.documentId().equals(expectedId))));
		item.put("anyHit", expected.stream().anyMatch(expectedId ->
				retained.stream().anyMatch(hit -> hit.documentId().equals(expectedId))));
		item.put("mrrContribution", rank == 0 ? 0 : 1.0 / rank);
		ArrayNode candidateData = item.putArray("candidates");
		for (int index = 0; index < candidates.size(); index++) {
			KnowledgeSearchHit hit = candidates.get(index);
			ObjectNode candidate = candidateData.addObject();
			candidate.put("rank", index + 1);
			candidate.put("documentId", strategy.documents().inverse(hit.documentId()));
			candidate.put("filename", hit.filename());
			candidate.put("chunkId", hit.chunkId().toString());
			candidate.put("score", hit.score());
			candidate.put("retained", retained.contains(hit));
			candidate.put("text", hit.text());
		}
		item.put("answer", stream.answer());
		item.put("refusalType", refusalType);
		item.set("citations", objectMapper.valueToTree(citedLogicalIds));
		item.put("citationSupported", citationSupported);
		item.put("latencyMs", latencyMs);
		item.put("calls", cost.calls());
		item.put("actualCostUsd", cost.actualCostUsd());
		item.put("unknownReservations", cost.unknownReservations());
		assertThat(cost.calls()).isLessThanOrEqualTo(1);
		return item;
	}

	private void populateSummary(ObjectNode report, ArrayNode results) {
		for (String strategy : List.of("EXP-07", "EXP-08")) {
			int answerable = 0;
			int anyHit = 0;
			int allEvidence = 0;
			int cross = 0;
			int crossAll = 0;
			int noAnswer = 0;
			int filtered = 0;
			int citationSupported = 0;
			int citationDenominator = 0;
			double reciprocalRank = 0;
			for (JsonNode item : results) {
				if (!strategy.equals(item.path("strategy").asText())) {
					continue;
				}
				if (item.path("answerable").asBoolean()) {
					answerable++;
					if (item.path("anyHit").asBoolean()) {
						anyHit++;
					}
					if (item.path("allEvidence").asBoolean()) {
						allEvidence++;
					}
					reciprocalRank += item.path("mrrContribution").asDouble();
					if (item.path("category").asText().equals("cross_document")) {
						cross++;
						if (item.path("allEvidence").asBoolean()) {
							crossAll++;
						}
					}
				}
				else {
					noAnswer++;
					if (item.path("refusalType").asText().equals("PROGRAM")) {
						filtered++;
					}
				}
				citationDenominator++;
				if (item.path("citationSupported").asBoolean()) {
					citationSupported++;
				}
			}
			ObjectNode summary = report.withObject("/summary").withObject(strategy);
			summary.put("answerable", answerable);
			summary.put("anyHitAt5", answerable == 0 ? 0 : (double) anyHit / answerable);
			summary.put("anyHitAt5Numerator", anyHit);
			summary.put("allEvidenceAt5", answerable == 0 ? 0 : (double) allEvidence / answerable);
			summary.put("allEvidenceAt5Numerator", allEvidence);
			summary.put("mrrAt5", answerable == 0 ? 0 : reciprocalRank / answerable);
			summary.put("crossDocument", cross);
			summary.put("crossDocumentAllEvidence", cross == 0
					? 0 : (double) crossAll / cross);
			summary.put("crossDocumentAllEvidenceNumerator", crossAll);
			summary.put("noAnswer", noAnswer);
			summary.put("programRefusals", filtered);
			summary.put("programRefusalRate", noAnswer == 0 ? 0 : (double) filtered / noAnswer);
			summary.put("citationSupported", citationSupported);
			summary.put("citationSupportRate", citationDenominator == 0
					? 0 : (double) citationSupported / citationDenominator);
		}
	}

	private void writeManual(Path path, ArrayNode results) throws Exception {
		ObjectNode manual = objectMapper.createObjectNode();
		manual.put("reviewStatus", "PENDING");
		manual.put("manualFactReview", "REQUIRED");
		manual.put("automatedResultIsNotHumanAcceptance", true);
		ArrayNode questions = manual.putArray("questions");
		for (JsonNode result : results) {
			ObjectNode item = questions.addObject();
			item.put("strategy", result.path("strategy").asText());
			item.put("sourceDataset", result.path("sourceDataset").asText());
			item.put("id", result.path("id").asText());
			item.put("question", result.path("question").asText());
			item.set("expectedFacts", result.path("expectedFacts"));
			item.put("answer", result.path("answer").asText());
			item.set("citations", result.path("citations"));
			item.put("factSupported", "PENDING");
			item.put("reviewer", "");
			item.put("reviewedAt", "");
		}
		write(path, manual);
	}

	private ChatStatusView assertGrantReady() {
		ChatStatusView status = authorization.status();
		assertThat(status.mode()).isEqualTo("LIVE");
		assertThat(status.authorizationState()).isEqualTo("ACTIVE");
		assertThat(jdbc.sql("""
				select rag_allowed from live_grant
				where grant_key = :grantKey and environment = 'PRODUCT'
				""")
			.param("grantKey", requiredEnvironment("RAGENT_EXP0708_GRANT_KEY"))
			.query(Boolean.class)
			.single()).isTrue();
		assertThat(status.maxCalls() - status.usedCalls()).isEqualTo(MAX_CALLS);
		assertThat(status.availableUsd()).isGreaterThanOrEqualTo(MAX_COST_USD);
		assertThat(status.unknownReservations()).isZero();
		assertThat(status.unreleasedReservationUsd()).isZero();
		return status;
	}

	private UUID createAccount() {
		UUID id = UUID.randomUUID();
		Instant now = Instant.now();
		jdbc.sql("""
				insert into account
					(id, username, password_hash, enabled, session_version, created_at, updated_at)
				values (:id, :username, :hash, true, 0, :now, :now)
				""")
			.param("id", id)
			.param("username", "knowledge-exp0708-" + id.toString().substring(0, 8))
			.param("hash", passwordEncoder.encode(PASSWORD))
			.param("now", Timestamp.from(now))
			.update();
		return id;
	}

	private NameMaps evaluateNames() {
		UUID id = jdbc.sql("select id from account where username like 'knowledge-exp0708-%' order by created_at desc limit 1")
			.query(UUID.class).single();
		String username = jdbc.sql("select username from account where id=:id")
			.param("id", id).query(String.class).single();
		return new NameMaps(id, username);
	}

	private UUID createKnowledgeBase(UUID accountId, String name) {
		return knowledge.create(accountId, name).id();
	}

	private DocumentMap uploadAll(UUID accountId, UUID knowledgeBaseId) throws Exception {
		DocumentMap byLogicalId = new DocumentMap();
		Map<String, JsonNode> documents = new LinkedHashMap<>();
		for (String resource : RESOURCES) {
			JsonNode dataset = objectMapper.readTree(resourceBytes(resource));
			for (JsonNode document : dataset.path("documents")) {
				documents.put(document.path("id").asText(), document);
			}
		}
		for (String logicalId : EXPECTED_DOCUMENTS) {
			JsonNode document = documents.get(logicalId);
			if (document == null) {
				throw new IllegalStateException("Missing document " + logicalId);
			}
			DocumentView uploaded = knowledge.upload(accountId, knowledgeBaseId,
					document.path("filename").asText(),
					document.path("text").asText().getBytes(StandardCharsets.UTF_8));
			awaitReady(accountId, knowledgeBaseId, uploaded.id());
			byLogicalId.add(logicalId, uploaded.id());
		}
		return byLogicalId;
	}

	private List<Question> questions() throws Exception {
		List<Question> questions = new ArrayList<>();
		for (String resource : RESOURCES) {
			JsonNode dataset = objectMapper.readTree(resourceBytes(resource));
			String source = resource.substring(resource.lastIndexOf('/') + 1);
			for (JsonNode question : dataset.path("questions")) {
				List<String> expected = new ArrayList<>();
				if (question.has("expectedDocumentIds")) {
					question.path("expectedDocumentIds").forEach(node -> expected.add(node.asText()));
				}
				else if (question.path("expectedDocumentId").isTextual()) {
					expected.add(question.path("expectedDocumentId").asText());
				}
				List<String> facts = new ArrayList<>();
				if (question.has("expectedFacts")) {
					question.path("expectedFacts").forEach(node -> facts.add(node.asText()));
				}
				questions.add(new Question(source, question.path("id").asText(),
						question.path("category").asText(), question.path("question").asText(),
						question.path("answerable").asBoolean(), List.copyOf(expected),
						List.copyOf(facts)));
			}
		}
		return List.copyOf(questions);
	}

	private StreamResult stream(KnowledgeTestSupport.LoginResult login,
			KnowledgeTestSupport.CsrfProof csrf, UUID conversationId, UUID runId, String message)
			throws Exception {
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
		List<UUID> cited = new ArrayList<>();
		for (JsonNode citation : done.path("citations")) {
			cited.add(UUID.fromString(citation.path("documentId").asText()));
		}
		return new StreamResult(answer, List.copyOf(cited));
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

	private DocumentView awaitReady(UUID accountId, UUID knowledgeBaseId, UUID documentId)
			throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
		while (System.nanoTime() < deadline) {
			DocumentView document = knowledge.document(accountId, knowledgeBaseId, documentId);
			if ("READY".equals(document.status()) && "READY".equals(document.versionStatus())) {
				return document;
			}
			if ("FAILED".equals(document.status())
					|| "FAILED".equals(document.versionStatus())) {
				throw new AssertionError("Experiment document failed: " + document.failureCode());
			}
			Thread.sleep(50);
		}
		throw new AssertionError("Experiment document did not become READY");
	}

	private CostTotal runCost(UUID runId) {
		return jdbc.sql("""
				select count(*) as calls,
					coalesce(sum(case when cost_state='KNOWN' then actual_cost_usd else 0 end), 0)
						as actual_cost,
					coalesce(sum(case when cost_state='UNKNOWN' then reserved_cost_usd else 0 end), 0)
						as unknown_reserved,
					count(*) filter (where usage_state='UNKNOWN') as unknown_reservations
				from model_attempt where run_id=:runId
				""")
			.param("runId", runId)
			.query((rs, row) -> new CostTotal(rs.getLong("calls"),
					rs.getBigDecimal("actual_cost"), rs.getBigDecimal("unknown_reserved"),
					rs.getLong("unknown_reservations")))
			.single();
	}

	private CostTotal accountCost(UUID accountId) {
		return jdbc.sql("""
				select count(*) as calls,
					coalesce(sum(case when cost_state='KNOWN' then actual_cost_usd else 0 end), 0)
						as actual_cost,
					coalesce(sum(case when cost_state='UNKNOWN' then reserved_cost_usd else 0 end), 0)
						as unknown_reserved,
					count(*) filter (where usage_state='UNKNOWN') as unknown_reservations
				from model_attempt where run_id in
					(select id from chat_run where account_id=:accountId)
				""")
			.param("accountId", accountId)
			.query((rs, row) -> new CostTotal(rs.getLong("calls"),
					rs.getBigDecimal("actual_cost"), rs.getBigDecimal("unknown_reserved"),
					rs.getLong("unknown_reservations")))
			.single();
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

	private byte[] resourceBytes(String resource) throws Exception {
		try (InputStream input = getClass().getResourceAsStream(resource)) {
			if (input == null) {
				throw new IllegalStateException("Missing resource " + resource);
			}
			return input.readAllBytes();
		}
	}

	private void write(Path path, JsonNode node) throws Exception {
		Files.createDirectories(path.getParent());
		Files.writeString(path, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(node),
				StandardCharsets.UTF_8);
	}

	private static int firstExpectedRank(List<KnowledgeSearchHit> hits, Set<UUID> expected) {
		for (int index = 0; index < hits.size(); index++) {
			if (expected.contains(hits.get(index).documentId())) {
				return index + 1;
			}
		}
		return 0;
	}

	private boolean citationSupported(Question question, List<String> cited) {
		Set<String> actual = new HashSet<>(cited);
		Set<String> expected = new HashSet<>(question.expectedDocumentIds());
		return question.answerable()
				? !actual.isEmpty() && actual.equals(expected) : actual.isEmpty();
	}

	private static String requiredEnvironment(String name) {
		String value = System.getenv(name);
		if (value == null || value.isBlank()) {
			throw new IllegalStateException(name + " is required");
		}
		return value;
	}

	private record NameMaps(UUID id, String username) {
	}

	private record Strategy(String name, UUID knowledgeBaseId, DocumentMap documents,
			boolean threshold) {
	}

	private record Question(String sourceDataset, String id, String category, String question,
			boolean answerable, List<String> expectedDocumentIds, List<String> expectedFacts) {
	}

	private record StreamResult(String answer, List<UUID> citedDocumentIds) {
	}

	private record CostTotal(long calls, BigDecimal actualCostUsd,
			BigDecimal unknownReservedCostUsd, long unknownReservations) {
	}

	private static final class DocumentMap {

		private final Map<String, UUID> names = new LinkedHashMap<>();
		private final Map<UUID, String> ids = new HashMap<>();

		void add(String name, UUID id) {
			names.put(name, id);
			ids.put(id, name);
		}

		UUID get(String name) {
			return names.get(name);
		}

		String inverse(UUID id) {
			return ids.getOrDefault(id, "unknown");
		}
	}

	@TestConfiguration
	static class ExperimentConfiguration {

		@Bean
		@Primary
		ExperimentRetriever experimentRetriever(KnowledgeSearchService search) {
			return new ExperimentRetriever(search);
		}
	}

	static final class ExperimentRetriever implements RagRetriever {

		private final KnowledgeSearchService search;
		private final Map<String, List<RagEvidence>> captured = new ConcurrentHashMap<>();
		private volatile UUID exp07KnowledgeBaseId;
		private volatile UUID exp08KnowledgeBaseId;

		ExperimentRetriever(KnowledgeSearchService search) {
			this.search = search;
		}

		void configure(UUID exp07, UUID exp08) {
			this.exp07KnowledgeBaseId = exp07;
			this.exp08KnowledgeBaseId = exp08;
		}

		@Override
		public List<RagEvidence> retrieve(UUID accountId, UUID knowledgeBaseId, String query,
				int limit, Duration timeout) {
			List<KnowledgeSearchHit> hits = search.search(accountId, knowledgeBaseId,
					new KnowledgeSearchRequest(query, limit), timeout);
			List<KnowledgeSearchHit> retained = knowledgeBaseId.equals(exp08KnowledgeBaseId)
					? hits.stream().filter(hit -> hit.score() >= EXP08_THRESHOLD).toList()
					: hits;
			List<RagEvidence> evidence = retained.stream()
				.map(hit -> new RagEvidence(hit.documentId(), hit.versionId(), hit.chunkId(),
						hit.filename(), hit.text(), hit.startOffset(), hit.endOffset(), hit.score()))
				.toList();
			captured.put(key(knowledgeBaseId, query), evidence);
			return evidence;
		}

		List<RagEvidence> evidence(UUID knowledgeBaseId, String query) {
			return captured.getOrDefault(key(knowledgeBaseId, query), List.of());
		}

		@Override
		public int maxQueryCodePoints() {
			return KnowledgeSearchService.MAX_QUERY_CODE_POINTS;
		}

		private static String key(UUID knowledgeBaseId, String query) {
			return knowledgeBaseId + "\n" + query;
		}
	}
}
