package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import dev.ragent.next.knowledge.AdvancedRagEvaluation.Metrics;
import dev.ragent.next.knowledge.AdvancedRagEvaluation.RequiredFact;
import dev.ragent.next.knowledge.AdvancedRagEvaluation.SupportRange;
import dev.ragent.next.knowledge.AdvancedRagScoring.ChunkId;
import dev.ragent.next.knowledge.AdvancedRagScoring.ResearchChunk;
import dev.ragent.next.knowledge.AdvancedRagScoring.ScoredChunk;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariables;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@EnabledIfEnvironmentVariables({
		@EnabledIfEnvironmentVariable(named = "RAGENT_F18_B_ENABLED", matches = "true"),
		@EnabledIfEnvironmentVariable(named = "RAGENT_F18_B_MODE", matches = "REAL_LOCAL"),
		@EnabledIfEnvironmentVariable(named = "RAGENT_OLLAMA_EVAL_URL", matches = ".+")
})
@Timeout(1200)
@SpringBootTest
@ActiveProfiles("test")
@Import(AdvancedRagLocalEmbeddingTests.EmbeddingWrapConfiguration.class)
class AdvancedRagLocalEmbeddingTests {

	private static final String MODEL = "qwen3-embedding:0.6b";
	private static final String DIGEST =
			"ac6da0dfba84a81fdbfbaf330198c33cd77c4cdfc53e8bc50eb581914a15621d";
	private static final String DATASET_SHA =
			"1294a28927454bbaa681153e27adf3ef7e477143562dd9d3d3f5fb7e7f6cc4d5";
	private static final String RULES_SHA =
			"359414674d714de6c1c023e578cd4e415b4b8134036771022fc026078b6af0f8";
	private static final String DATASET_RESOURCE = AdvancedRagOfflineStudy.CALIBRATION_RESOURCE;
	private static final String RULES_RESOURCE = AdvancedRagOfflineStudy.RULES_RESOURCE;
	private static final String BASE_SHA = "ec883606389fde776b94badf7772dac174334f8c";
	private static final int MAX_EMBED_REQUESTS = 34;
	private static final int MAX_TAGS_REQUESTS = 1;
	private static volatile AdvancedRagHttpBudgetProxy proxy;

	@Autowired
	private KnowledgeEmbeddingClient embeddingClient;

	@Autowired
	private KnowledgeSearchService search;

	@Autowired
	private KnowledgeService knowledge;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private PasswordEncoder passwordEncoder;

	@Autowired
	private ObjectMapper objectMapper;

	@DynamicPropertySource
	static void localStudyProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> requiredEnvironment("RAGENT_TEST_DB_URL"));
		registry.add("spring.datasource.username",
				() -> requiredEnvironment("RAGENT_TEST_DB_USER"));
		registry.add("spring.datasource.password",
				() -> requiredEnvironment("RAGENT_TEST_DB_PASSWORD"));
		registry.add("app.knowledge.embedding.mode", () -> "ollama");
		registry.add("app.knowledge.embedding.base-url", () -> proxy().baseUrl().toString());
		registry.add("app.knowledge.embedding.model", () -> MODEL);
		registry.add("app.knowledge.embedding.model-digest", () -> DIGEST);
		registry.add("app.knowledge.embedding.dimension", () -> "1024");
		registry.add("app.knowledge.embedding.timeout", () -> "30s");
		registry.add("app.knowledge.embedding.batch-size", () -> "4");
		registry.add("app.knowledge.ingestion.deadline", () -> "120s");
		registry.add("app.chat.mode", () -> "fake");
	}

	@AfterAll
	static void closeBudgetProxy() {
		if (proxy != null) {
			proxy.close();
		}
	}

	@Test
	void executesFixedRealLocalDenseAndOfflineComparisonOnce() throws Exception {
		ObjectNode report = MAPPER.createObjectNode();
		report.put("schemaVersion", 1);
		report.put("study", "F-18 checkpoint B");
		report.put("status", "IN_PROGRESS");
		report.put("baseCommit", BASE_SHA);
		report.put("sourceCommit", requiredEnvironment("RAGENT_F18_SOURCE_COMMIT"));
		report.put("sourceTree", requiredEnvironment("RAGENT_F18_SOURCE_TREE"));
		report.put("command", environmentOrDefault("RAGENT_F18_COMMAND",
				".\\mvnw.cmd -q -Dtest=AdvancedRagLocalEmbeddingTests test"));
		try {
			runStudy(report);
			report.put("status", "REAL_LOCAL_COMPLETED");
			report.put("f18Status", "IN_PROGRESS");
			report.put("f19Status", "PENDING_MAINTAINER_SELECTION");
		}
		catch (Throwable exception) {
			report.put("status", "FAILED");
			report.put("errorType", exception.getClass().getName());
			report.put("errorMessage", safeMessage(exception));
			writeReport(report);
			throw exception;
		}
		writeReport(report);
	}

	private void runStudy(ObjectNode report) throws Exception {
		Dataset dataset = loadDataset();
		Rules rules = loadRules();
		AdvancedRagStudyEmbeddingClient study = studyClient();
		study.registerQueries(dataset.questions().stream().map(Question::question).toList());
		assertThat(dataset.documents()).hasSize(8);
		assertThat(dataset.questions()).hasSize(24);
		assertThat(study.identity().provider()).isEqualTo("ollama");
		assertThat(study.identity().model()).isEqualTo(MODEL);
		assertThat(study.identity().digest()).isEqualTo(DIGEST);
		assertThat(study.identity().dimension()).isEqualTo(1024);
		assertThat(study.identity().inputStrategy()).isEqualTo("exact-unicode-text-no-truncate-v1");

		AdvancedRagHttpBudgetProxy.Snapshot before = proxy().snapshot();
		assertThat(before.tagsAttempts()).isEqualTo(1);
		assertThat(before.tagsSucceeded()).isEqualTo(1);
		assertThat(before.embedAttempts()).isZero();
		assertThat(before.embedBeforeVerifiedTags()).isFalse();

		String probeQuery = dataset.questions().getFirst().question();
		long coldStarted = System.nanoTime();
		study.probeDirect(probeQuery, Instant.now().plusSeconds(30));
		long coldMs = elapsedMillis(coldStarted);
		long hotStarted = System.nanoTime();
		study.probeDirect(probeQuery, Instant.now().plusSeconds(30));
		long hotMs = elapsedMillis(hotStarted);
		assertThat(proxy().snapshot().embedAttempts()).isEqualTo(2);
		assertThat(proxy().snapshot().firstEmbedAfterVerifiedTags()).isTrue();

		UUID accountId = createAccount();
		UUID knowledgeBaseId = knowledge.create(accountId, "F-18 B calibration v1").id();
		ArrayNode documentResults = report.putArray("documents");
		for (Document document : dataset.documents()) {
			long started = System.nanoTime();
			DocumentView uploaded = knowledge.upload(accountId, knowledgeBaseId,
					document.filename(), document.text().getBytes(StandardCharsets.UTF_8));
			DocumentView ready = awaitReady(accountId, knowledgeBaseId, uploaded.id());
			ObjectNode node = documentResults.addObject();
			node.put("logicalDocumentId", document.id());
			node.put("documentId", uploaded.id().toString());
			node.put("filename", document.filename());
			node.put("status", ready.status());
			node.put("versionStatus", ready.versionStatus());
			node.put("ingestionElapsedMs", elapsedMillis(started));
			node.put("textSha256", document.textSha256());
		}
		assertThat(proxy().snapshot().embedAttempts()).isEqualTo(10);

		List<DbChunk> chunks = loadChunks(accountId, knowledgeBaseId, study.identity(), null);
		validateChunkSet(dataset.documents(), chunks);
		Map<UUID, DbChunk> byChunkUuid = new LinkedHashMap<>();
		for (DbChunk chunk : chunks) {
			byChunkUuid.put(chunk.chunkUuid(), chunk);
		}
		List<ResearchChunk> corpus = chunks.stream()
			.map(chunk -> new ResearchChunk(new ChunkId(chunk.logicalDocumentId(),
					chunk.startOffset(), chunk.endOffset()), chunk.text()))
			.sorted(Comparator.comparing(ResearchChunk::id))
			.toList();
		assertThat(corpus).hasSize(10);

		Map<String, Aggregate> aggregates = new LinkedHashMap<>();
		for (Config config : rules.configs()) {
			aggregates.put(config.id(), new Aggregate());
		}
		ArrayNode questionResults = report.putArray("questions");
		List<Long> queryEmbedLatencies = new ArrayList<>();
		float[] queryEmbedding = null;
		for (Question question : dataset.questions()) {
			long started = System.nanoTime();
			KnowledgeEmbeddingClient.EmbeddingResult queryResult = study.embed(
					List.of(question.question()), Instant.now().plusSeconds(30));
			long queryEmbedMs = elapsedMillis(started);
			queryEmbedLatencies.add(queryEmbedMs);
			queryEmbedding = queryResult.vectors().getFirst();
			assertThat(queryResult.vectors()).hasSize(1);
			assertThat(queryEmbedding).hasSize(1024);

			long searchStarted = System.nanoTime();
			List<KnowledgeSearchHit> productionHits = search.search(accountId, knowledgeBaseId,
					new KnowledgeSearchRequest(question.question(), 5), Duration.ofSeconds(30));
			long productionSearchMs = elapsedMillis(searchStarted);
			assertThat(productionHits).hasSize(5);

			List<DbChunk> scoredDbChunks = loadChunks(accountId, knowledgeBaseId,
					study.identity(), queryEmbedding);
			List<ScoredChunk> denseSorted = scoredDbChunks.stream()
				.map(row -> new ScoredChunk(new ResearchChunk(new ChunkId(row.logicalDocumentId(),
						row.startOffset(), row.endOffset()), row.text()), row.score()))
				.sorted(DENSE_ORDER)
				.toList();
			assertThat(denseSorted).hasSize(10);

			List<String> productionIds = productionHits.stream()
				.map(hit -> {
					DbChunk row = byChunkUuid.get(hit.chunkId());
					assertThat(row).as("production search chunk must be in legal set").isNotNull();
					return chunkLabel(row.logicalDocumentId(), row.startOffset(), row.endOffset());
				})
				.toList();
			List<String> denseIds = denseSorted.stream()
				.map(item -> chunkLabel(item.chunk().id()))
				.toList();
			assertThat(productionIds).containsExactlyElementsOf(denseIds.subList(0, 5));

			List<ScoredChunk> simpleRows = AdvancedRagScoring.simpleLexical(
					corpus, question.question(), 20);
			List<ScoredChunk> bm25Rows = AdvancedRagScoring.bm25(
					corpus, question.question(), rules.bm25K1(), rules.bm25B(), 20);
			Map<String, Outcome> outcomes = new LinkedHashMap<>();
			for (Config config : rules.configs()) {
				Outcome outcome = evaluateConfig(config, denseSorted, simpleRows, bm25Rows,
						corpus, question.requiredFacts(), rules);
				outcomes.put(config.id(), outcome);
				aggregates.get(config.id()).add(question, outcome);
			}
			ObjectNode questionNode = questionResults.addObject();
			questionNode.put("id", question.id());
			questionNode.put("category", question.category());
			questionNode.put("question", question.question());
			questionNode.put("answerable", question.answerable());
			ArrayNode facts = questionNode.putArray("requiredFacts");
			for (RequiredFact fact : question.requiredFacts()) {
				ObjectNode factNode = facts.addObject();
				factNode.put("id", fact.id());
				ArrayNode alternatives = factNode.putArray("alternatives");
				for (SupportRange support : fact.alternatives()) {
					ObjectNode item = alternatives.addObject();
					item.put("documentId", support.documentId());
					item.put("startOffset", support.startOffset());
					item.put("endOffset", support.endOffset());
				}
			}
			ArrayNode legal = questionNode.putArray("legalCandidates");
			for (int index = 0; index < denseSorted.size(); index++) {
				ScoredChunk candidate = denseSorted.get(index);
				DbChunk row = scoredDbChunks.stream()
					.filter(value -> chunkLabel(value.logicalDocumentId(),
							value.startOffset(), value.endOffset()).equals(
									chunkLabel(candidate.chunk().id())))
					.findFirst()
					.orElseThrow();
				ObjectNode node = legal.addObject();
				node.put("rank", index + 1);
				node.put("chunkId", chunkLabel(candidate.chunk().id()));
				node.put("documentId", row.logicalDocumentId());
				node.put("filename", row.filename());
				node.put("startOffset", row.startOffset());
				node.put("endOffset", row.endOffset());
				node.put("denseScore", candidate.score());
				node.put("text", candidate.chunk().text());
			}
			ArrayNode production = questionNode.putArray("productionExp07Top5");
			for (int index = 0; index < productionHits.size(); index++) {
				KnowledgeSearchHit hit = productionHits.get(index);
				DbChunk row = byChunkUuid.get(hit.chunkId());
				ObjectNode node = production.addObject();
				node.put("rank", index + 1);
				node.put("chunkId", chunkLabel(row.logicalDocumentId(),
						row.startOffset(), row.endOffset()));
				node.put("score", hit.score());
			}
			questionNode.put("productionMatchesLegalDenseTop5", true);
			questionNode.put("queryEmbeddingMs", queryEmbedMs);
			questionNode.put("productionSearchWithCachedQueryMs", productionSearchMs);
			ArrayNode configs = questionNode.putArray("configs");
			for (Config config : rules.configs()) {
				Outcome outcome = outcomes.get(config.id());
				ObjectNode configNode = configs.addObject();
				configNode.put("id", config.id());
				configNode.put("candidateDepth", config.candidateDepth());
				configNode.put("finalTopK", config.finalTopK());
				configNode.put("candidatePoolRawEntries", outcome.candidateRaw());
				configNode.put("candidatePoolUniqueChunks", outcome.candidateUnique());
				configNode.put("finalSize", outcome.finalRanking().size());
				if (config.candidateDepth() == 10 || config.candidateDepth() == 20) {
					configNode.put("depthComparison", "NOT_INFORMATIVE");
				}
				ArrayNode ranking = configNode.putArray("finalRanking");
				for (int index = 0; index < outcome.finalRanking().size(); index++) {
					RankedItem item = outcome.finalRanking().get(index);
					ObjectNode rank = ranking.addObject();
					rank.put("rank", index + 1);
					rank.put("chunkId", chunkLabel(item.chunk().id()));
					rank.put("score", item.score());
					if (item.denseRank() != null) {
						rank.put("denseRank", item.denseRank());
					}
					if (item.sparseRank() != null) {
						rank.put("sparseRank", item.sparseRank());
					}
					ArrayNode covered = rank.putArray("coveredFacts");
					for (RequiredFact fact : question.requiredFacts()) {
						if (AdvancedRagEvaluation.chunkSupportsFact(item.chunk(), fact)) {
							covered.add(fact.id());
						}
					}
				}
				if (outcome.metrics() != null) {
					Metrics metric = outcome.metrics();
					ObjectNode metricNode = configNode.putObject("metrics");
					metricNode.put("documentAnyHit", metric.documentAnyHit());
					metricNode.put("documentMrr", metric.documentMrr());
					metricNode.put("requiredFacts", metric.requiredFacts());
					metricNode.put("coveredFacts", metric.coveredFacts());
					metricNode.put("factRecall", metric.factRecall());
					metricNode.put("factAllEvidence", metric.factAllEvidence());
					metricNode.put("ndcgAt5", metric.ndcg());
					metricNode.put("candidatePoolCoveredFacts", metric.poolCoveredFacts());
					metricNode.put("candidateToContextLoss",
							metric.candidateToContextLoss());
					ArrayNode coveredIds = metricNode.putArray("coveredFactIds");
					metric.coveredFactIds().forEach(coveredIds::add);
					ArrayNode missedIds = metricNode.putArray("missedFactIds");
					metric.missedFactIds().forEach(missedIds::add);
					ArrayNode lostIds = metricNode.putArray("lostFactIds");
					metric.lostFactIds().forEach(lostIds::add);
					ObjectNode missReasons = configNode.putObject("missReasons");
					outcome.missReasons().forEach(missReasons::put);
				}
				else {
					configNode.put("metrics", "NOT_APPLICABLE_NO_GOLD");
					configNode.put("actualRefusal", "NOT_RUN_NO_MODEL");
				}
			}
		}
		AdvancedRagHttpBudgetProxy.Snapshot calls = proxy().snapshot();
		AdvancedRagStudyEmbeddingClient.Snapshot logical = study.snapshot();
		assertThat(calls.embedAttempts()).isEqualTo(MAX_EMBED_REQUESTS);
		assertThat(calls.embedForwarded()).isEqualTo(MAX_EMBED_REQUESTS);
		assertThat(calls.embedRejected()).isZero();
		assertThat(calls.tagsAttempts()).isEqualTo(1);
		assertThat(calls.tagsSucceeded()).isEqualTo(1);
		assertThat(calls.unexpectedRequests()).isZero();
		assertThat(calls.embedBeforeVerifiedTags()).isFalse();
		assertThat(calls.firstEmbedAfterVerifiedTags()).isTrue();
		assertThat(calls.observedModelName()).isEqualTo(MODEL);
		assertThat(calls.observedModelDigest()).isEqualTo(DIGEST);
		assertThat(logical.queryPhysicalEmbeds()).isEqualTo(24);
		assertThat(logical.queryCacheHits()).isEqualTo(24);
		assertThat(logical.directProbes()).isEqualTo(2);
		assertThat(logical.delegateCalls()).isEqualTo(34);

		ObjectNode accounting = report.putObject("callAccounting");
		accounting.put("maxEmbedRequests", MAX_EMBED_REQUESTS);
		accounting.put("embedAttempts", calls.embedAttempts());
		accounting.put("embedForwarded", calls.embedForwarded());
		accounting.put("embedRejected", calls.embedRejected());
		accounting.put("tagsAttempts", calls.tagsAttempts());
		accounting.put("tagsForwarded", calls.tagsForwarded());
		accounting.put("tagsSucceeded", calls.tagsSucceeded());
		accounting.put("unexpectedRequests", calls.unexpectedRequests());
		accounting.put("embedBeforeVerifiedTags", calls.embedBeforeVerifiedTags());
		accounting.put("firstEmbedAfterVerifiedTags",
				calls.firstEmbedAfterVerifiedTags());
		accounting.put("queryPhysicalEmbeds", logical.queryPhysicalEmbeds());
		accounting.put("queryCacheHits", logical.queryCacheHits());
		accounting.put("directProbes", logical.directProbes());
		accounting.put("delegateEmbedCalls", logical.delegateCalls());
		accounting.put("ingestionEmbeds", 8);
		accounting.put("coldHotProbes", 2);
		accounting.put("calibrationQueries", 24);
		accounting.put("reconciliation", "EXACT");

		ObjectNode modelIdentity = report.putObject("modelIdentity");
		modelIdentity.put("configuredProvider", study.identity().provider());
		modelIdentity.put("configuredModel", study.identity().model());
		modelIdentity.put("configuredDigest", study.identity().digest());
		modelIdentity.put("configuredDimension", study.identity().dimension());
		modelIdentity.put("configuredInputStrategy", study.identity().inputStrategy());
		modelIdentity.put("observedTagsModelName", calls.observedModelName());
		modelIdentity.put("observedTagsDigest", calls.observedModelDigest());

		ObjectNode latency = report.putObject("latency");
		latency.put("coldProbeMs", coldMs);
		latency.put("hotProbeMs", hotMs);
		latency.put("queryEmbedCount", queryEmbedLatencies.size());
		latency.put("queryEmbedP50Ms", percentile(queryEmbedLatencies, 0.50));
		latency.put("queryEmbedP95Ms", percentile(queryEmbedLatencies, 0.95));
		ArrayNode queryLatency = latency.putArray("queryEmbedMs");
		queryEmbedLatencies.forEach(queryLatency::add);

		ObjectNode captures = report.putObject("capture");
		captures.put("modelIdentityVerifiedBeforeAnyEmbed", calls.firstEmbedAfterVerifiedTags());
		captures.put("queryEmbeddingReuse", logical.queryCacheHits() == 24
				&& logical.queryPhysicalEmbeds() == 24);
		captures.put("denseRealOllama", true);
		captures.put("syntheticDenseUsed", false);
		captures.put("holdoutRead", false);
		captures.put("generationModelCalled", false);
		captures.put("liveKeyOrGrantUsed", false);

		ObjectNode database = report.putObject("database");
		DbIdentity dbIdentity = dbIdentity();
		assertThat(dbIdentity.role()).isEqualTo("ragent_f18");
		assertThat(dbIdentity.database()).isEqualTo("ragent_f18");
		assertThat(dbIdentity.superuser()).isIn("off", "false");
		assertThat(schemaVersion()).isEqualTo("8");
		database.put("database", dbIdentity.database());
		database.put("role", dbIdentity.role());
		database.put("superuser", dbIdentity.superuser());
		database.put("flywaySchemaVersion", schemaVersion());
		database.put("syntheticDocuments", 8);
		database.put("legalChunks", chunks.size());
		database.put("legalChunksInAuthorizedBase", 10);
		database.put("candidateRowsWithModelIdentity", 10);
		database.put("independentDatabase", true);

		report.set("configSummaries", configSummaries(rules, aggregates));
		report.set("depthAssessment", depthAssessment());
		report.set("q11Analysis", q11Analysis(questionResults, dataset));
		report.set("notRun", notRun());
	}

	private Outcome evaluateConfig(Config config, List<ScoredChunk> denseSorted,
			List<ScoredChunk> simpleRows, List<ScoredChunk> bm25Rows,
			List<ResearchChunk> corpus, List<RequiredFact> facts, Rules rules) {
		List<ScoredChunk> densePool = take(denseSorted, config.candidateDepth());
		List<ScoredChunk> sparseSource = switch (config.sparse()) {
			case "simple" -> simpleRows;
			case "bm25" -> bm25Rows;
			default -> List.of();
		};
		List<ScoredChunk> sparsePool = take(sparseSource, config.candidateDepth());
		List<ScoredChunk> rawPool;
		List<ScoredChunk> finalScoring;
		List<RankedItem> finalRanking;
		if ("dense".equals(config.kind())) {
			rawPool = densePool;
			finalScoring = take(densePool, config.finalTopK());
			finalRanking = channelRanking(finalScoring, denseSorted, null, false);
		}
		else if ("sparse".equals(config.kind())) {
			rawPool = sparsePool;
			finalScoring = sparsePool;
			finalRanking = channelRanking(finalScoring, null, sparseSource, true);
		}
		else if ("hybrid".equals(config.kind())) {
			rawPool = new ArrayList<>(densePool);
			rawPool.addAll(sparsePool);
			finalScoring = AdvancedRagScoring.reciprocalRankFusion(
					List.of(densePool, sparsePool),
					List.of(rules.denseWeight(), rules.sparseWeight()),
					rules.rrfK(), config.finalTopK());
			finalRanking = fusedRanking(finalScoring, denseSorted, sparseSource,
					densePool, sparsePool);
		}
		else {
			throw new IllegalArgumentException("Unknown configuration kind: " + config.kind());
		}
		List<ScoredChunk> uniquePool = uniqueScored(rawPool);
		Metrics metrics = facts.isEmpty() ? null : AdvancedRagEvaluation.evaluate(
				corpus, rawPool.stream().map(ScoredChunk::chunk).toList(),
				finalScoring.stream().map(ScoredChunk::chunk).toList(), facts);
		Map<String, String> misses = new LinkedHashMap<>();
		if (metrics != null) {
			for (String factId : metrics.missedFactIds()) {
				RequiredFact fact = facts.stream()
					.filter(item -> item.id().equals(factId))
					.findFirst()
					.orElseThrow();
				String reason;
				if (!AdvancedRagEvaluation.anyChunkSupportsFact(corpus, fact)) {
					reason = "chunk_boundary_split_or_uncovered_gold";
				}
				else if (!AdvancedRagEvaluation.anyChunkSupportsFact(
						uniquePool.stream().map(ScoredChunk::chunk).toList(), fact)) {
					reason = "candidate_miss";
				}
				else {
					reason = "candidate_to_context_loss";
				}
				misses.put(factId, reason);
			}
		}
		return new Outcome(config, rawPool.size(), uniquePool.size(), finalRanking,
				metrics, misses);
	}

	private ObjectNode q11Analysis(ArrayNode questions, Dataset dataset) {
		ObjectNode result = MAPPER.createObjectNode();
		Question q11 = dataset.questions().stream()
			.filter(question -> question.id().equals("q11"))
			.findFirst()
			.orElseThrow();
		result.put("id", q11.id());
		result.put("question", q11.question());
		ArrayNode facts = result.putArray("requiredFacts");
		for (RequiredFact fact : q11.requiredFacts()) {
			ObjectNode node = facts.addObject();
			node.put("id", fact.id());
			ArrayNode alternatives = node.putArray("alternatives");
			for (SupportRange support : fact.alternatives()) {
				ObjectNode item = alternatives.addObject();
				item.put("documentId", support.documentId());
				item.put("startOffset", support.startOffset());
				item.put("endOffset", support.endOffset());
			}
		}
		JsonNode reportQuestion = null;
		for (JsonNode question : questions) {
			if ("q11".equals(question.path("id").asText())) {
				reportQuestion = question;
			}
		}
		if (reportQuestion == null) {
			throw new IllegalStateException("q11 result missing");
		}
		result.set("productionExp07Top5", reportQuestion.path("productionExp07Top5"));
		ArrayNode selected = result.putArray("selectedConfigs");
		Set<String> ids = Set.of("AR-EXP-00-dense-top5", "AR-EXP-02-bm25-only",
				"AR-EXP-03-simple-rrf-20", "AR-EXP-04-bm25-rrf-20");
		for (JsonNode config : reportQuestion.path("configs")) {
			if (ids.contains(config.path("id").asText())) {
				selected.add(config.deepCopy());
			}
		}
		return result;
	}

	private void validateChunkSet(List<Document> documents, List<DbChunk> chunks) {
		KnowledgeChunker chunker = new KnowledgeChunker(600, 800, 80);
		Map<String, String> expected = new LinkedHashMap<>();
		for (Document document : documents) {
			for (KnowledgeChunk chunk : chunker.chunk(document.text())) {
				expected.put(chunkLabel(document.id(), chunk.startOffset(), chunk.endOffset()),
						chunk.text());
			}
		}
		Map<String, String> actual = new LinkedHashMap<>();
		for (DbChunk chunk : chunks) {
			actual.put(chunkLabel(chunk.logicalDocumentId(), chunk.startOffset(),
					chunk.endOffset()), chunk.text());
		}
		assertThat(actual).isEqualTo(expected);
		assertThat(chunks).hasSize(10);
	}

	private List<DbChunk> loadChunks(UUID accountId, UUID knowledgeBaseId,
			KnowledgeEmbeddingClient.Identity identity, float[] queryVector) {
		String vectorLiteral = queryVector == null ? null : KnowledgeVectors.literal(queryVector);
		String score = vectorLiteral == null ? "0.0"
				: "1 - (c.embedding <=> cast(:embedding as vector))";
		String order = vectorLiteral == null ? "order by d.filename, c.chunk_index"
				: "order by c.embedding <=> cast(:embedding as vector), d.filename, c.chunk_index";
		var spec = jdbc.sql("""
				select d.id as document_id, d.filename, v.id as version_id, c.id as chunk_id,
					c.chunk_index, c.content_text, c.start_offset, c.end_offset,
					%s as score
				from knowledge_base b
				join account active_account
					on active_account.id = b.account_id and active_account.enabled
				join knowledge_document d
					on d.knowledge_base_id = b.id and d.account_id = b.account_id
				join knowledge_document_version v
					on v.id = d.active_version_id and v.document_id = d.id
				join knowledge_chunk c on c.version_id = v.id
				where b.id = :knowledgeBaseId
					and b.account_id = :accountId
					and d.account_id = :accountId
					and d.status = 'READY'
					and v.status = 'READY'
					and v.embedding_provider = :provider
					and v.embedding_model = :model
					and v.embedding_model_digest = :digest
					and v.embedding_dimension = :dimension
					and v.embedding_input_strategy = :inputStrategy
				%s
				""".formatted(score, order))
			.param("accountId", accountId)
			.param("knowledgeBaseId", knowledgeBaseId)
			.param("provider", identity.provider())
			.param("model", identity.model())
			.param("digest", identity.digest())
			.param("dimension", identity.dimension())
			.param("inputStrategy", identity.inputStrategy());
		if (vectorLiteral != null) {
			spec = spec.param("embedding", vectorLiteral);
		}
		return spec.query((rs, row) -> new DbChunk(
				rs.getString("filename"), rs.getObject("document_id", UUID.class),
				rs.getObject("version_id", UUID.class), rs.getObject("chunk_id", UUID.class),
				rs.getInt("chunk_index"), rs.getString("content_text"),
				rs.getInt("start_offset"), rs.getInt("end_offset"), rs.getDouble("score")))
			.list();
	}

	private Dataset loadDataset() throws Exception {
		byte[] raw = resource(DATASET_RESOURCE);
		assertThat(sha256(raw)).isEqualTo(DATASET_SHA);
		JsonNode root = MAPPER.readTree(raw);
		assertThat(root.path("frozen").asBoolean()).isTrue();
		List<Document> documents = new ArrayList<>();
		for (JsonNode node : root.path("documents")) {
			String id = requiredText(node, "id");
			String filename = requiredText(node, "filename");
			String text = requiredText(node, "text");
			String textSha = requiredText(node, "textSha256");
			assertThat(sha256(text.getBytes(StandardCharsets.UTF_8))).isEqualTo(textSha);
			documents.add(new Document(id, filename, text, textSha));
		}
		List<Question> questions = new ArrayList<>();
		for (JsonNode node : root.path("questions")) {
			List<RequiredFact> facts = new ArrayList<>();
			for (JsonNode factNode : node.path("requiredFacts")) {
				List<SupportRange> alternatives = new ArrayList<>();
				for (JsonNode supportNode : factNode.path("alternatives")) {
					alternatives.add(new SupportRange(requiredText(supportNode, "documentId"),
							supportNode.path("startOffset").asInt(),
							supportNode.path("endOffset").asInt(),
							requiredText(supportNode, "quote")));
				}
				facts.add(new RequiredFact(requiredText(factNode, "id"), alternatives));
			}
			questions.add(new Question(requiredText(node, "id"),
					requiredText(node, "category"), requiredText(node, "question"),
					node.path("answerable").asBoolean(), facts));
		}
		assertThat(documents).hasSize(8);
		assertThat(questions).hasSize(24);
		assertThat(questions.stream().filter(Question::answerable).count()).isEqualTo(18);
		assertThat(questions.stream().filter(question -> !question.answerable()).count())
			.isEqualTo(6);
		return new Dataset(List.copyOf(documents), List.copyOf(questions));
	}

	private Rules loadRules() throws Exception {
		byte[] raw = resource(RULES_RESOURCE);
		assertThat(sha256(raw)).isEqualTo(RULES_SHA);
		JsonNode root = MAPPER.readTree(raw);
		List<Config> configs = new ArrayList<>();
		for (JsonNode node : root.path("configs")) {
			configs.add(new Config(requiredText(node, "id"), requiredText(node, "kind"),
					node.has("sparse") ? node.path("sparse").asText() : "",
					node.path("candidateDepth").asInt(), node.path("finalTopK").asInt()));
		}
		return new Rules(root.path("bm25").path("k1").asDouble(),
				root.path("bm25").path("b").asDouble(),
				root.path("rrf").path("k").asInt(),
				root.path("rrf").path("weights").path("dense").asDouble(),
				root.path("rrf").path("weights").path("sparse").asDouble(),
				configs);
	}

	private AdvancedRagStudyEmbeddingClient studyClient() {
		if (!(embeddingClient instanceof AdvancedRagStudyEmbeddingClient study)) {
			throw new IllegalStateException("Study embedding wrapper was not installed");
		}
		return study;
	}

	private static AdvancedRagHttpBudgetProxy proxy() {
		if (proxy == null) {
			synchronized (AdvancedRagLocalEmbeddingTests.class) {
				if (proxy == null) {
					proxy = new AdvancedRagHttpBudgetProxy(
							URI.create(requiredEnvironment("RAGENT_OLLAMA_EVAL_URL")),
							MAX_EMBED_REQUESTS, MAX_TAGS_REQUESTS, MODEL);
				}
			}
		}
		return proxy;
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
			.param("username", "f18-b-" + id.toString().substring(0, 8))
			.param("hash", passwordEncoder.encode("synthetic-f18-b-password"))
			.param("now", Timestamp.from(now))
			.update();
		return id;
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
				throw new AssertionError("F-18 B document did not become READY: "
						+ document.failureCode());
			}
			Thread.sleep(50);
		}
		throw new AssertionError("F-18 B document did not become READY within 120 seconds");
	}

	private String schemaVersion() {
		return jdbc.sql("""
				select version from flyway_schema_history
				order by installed_rank desc limit 1
				""").query(String.class).single();
	}

	private DbIdentity dbIdentity() {
		return jdbc.sql("""
				select current_user as role_name,
					current_database() as database_name,
					current_setting('is_superuser') as superuser
				""")
			.query((rs, row) -> new DbIdentity(rs.getString("role_name"),
					rs.getString("database_name"), rs.getString("superuser")))
			.single();
	}

	private ArrayNode configSummaries(Rules rules, Map<String, Aggregate> aggregates) {
		ArrayNode array = MAPPER.createArrayNode();
		for (Config config : rules.configs()) {
			Aggregate aggregate = aggregates.get(config.id());
			ObjectNode node = array.addObject();
			node.put("id", config.id());
			node.put("kind", config.kind());
			node.put("candidateDepth", config.candidateDepth());
			node.put("finalTopK", config.finalTopK());
			ObjectNode metrics = node.putObject("metrics");
			metrics.put("answerableQuestions", aggregate.answerableQuestions);
			metrics.put("noAnswerQuestions", aggregate.noAnswerQuestions);
			metrics.put("requiredFacts", aggregate.requiredFacts);
			metrics.put("coveredFacts", aggregate.coveredFacts);
			metrics.put("factRecallMicro", ratio(aggregate.coveredFacts, aggregate.requiredFacts));
			metrics.put("factRecallMacro",
					ratio(aggregate.factRecallSum, aggregate.answerableQuestions));
			metrics.put("allEvidence", aggregate.allEvidence);
			metrics.put("allEvidenceRate",
					ratio(aggregate.allEvidence, aggregate.answerableQuestions));
			metrics.put("documentAnyHit", aggregate.documentAnyHit);
			metrics.put("documentMrrAt5",
					ratio(aggregate.documentMrrSum, aggregate.answerableQuestions));
			metrics.put("ndcgAt5", ratio(aggregate.ndcgSum, aggregate.answerableQuestions));
			metrics.put("candidatePoolCoveredFacts", aggregate.poolCoveredFacts);
			metrics.put("candidateToContextLossFacts", aggregate.lossFacts);
			metrics.put("questionsWithCandidateToContextLoss", aggregate.questionsWithLoss);
			metrics.put("noAnswerActualRefusal", "NOT_RUN_NO_MODEL");
			ObjectNode failureCounts = metrics.putObject("failureCounts");
			aggregate.failureCounts.forEach(failureCounts::put);
		}
		return array;
	}

	private ObjectNode depthAssessment() {
		ObjectNode node = MAPPER.createObjectNode();
		node.put("status", "NOT_INFORMATIVE");
		node.put("reason",
				"The frozen calibration corpus has 10 Chunks; Top-10 and Top-20 depths include the same legal candidate universe");
		node.put("denseTop10AndTop20FinalUnchanged", true);
		node.put("hybridDepthComparisonClaimed", false);
		return node;
	}

	private ObjectNode notRun() {
		ObjectNode node = MAPPER.createObjectNode();
		node.put("independentHoldout", "NOT_RUN_SEALED_NOT_READ");
		node.put("generationModel", "NOT_STARTED");
		node.put("externalModelEgress", "NOT_CONFIGURED");
		node.put("modelDownload", "NOT_STARTED");
		node.put("f19", "NOT_STARTED");
		node.put("productionChanges", "NOT_AUTHORIZED");
		return node;
	}

	private void writeReport(ObjectNode report) throws Exception {
		String path = System.getenv("RAGENT_F18_B_REPORT");
		if (path == null || path.isBlank()) {
			return;
		}
		Path reportPath = Path.of(path);
		Files.createDirectories(reportPath.getParent());
		Files.writeString(reportPath, MAPPER.writerWithDefaultPrettyPrinter()
			.writeValueAsString(report), StandardCharsets.UTF_8);
	}

	private static String safeMessage(Throwable exception) {
		String message = exception.getMessage();
		if (message == null) {
			return exception.getClass().getSimpleName();
		}
		return message.length() <= 500 ? message : message.substring(0, 500);
	}

	private static List<ScoredChunk> uniqueScored(List<ScoredChunk> values) {
		Map<ChunkId, ScoredChunk> unique = new LinkedHashMap<>();
		for (ScoredChunk value : values) {
			unique.putIfAbsent(value.chunk().id(), value);
		}
		return List.copyOf(unique.values());
	}

	private static List<ScoredChunk> take(List<ScoredChunk> source, int limit) {
		return List.copyOf(source.subList(0, Math.min(limit, source.size())));
	}

	private static List<RankedItem> channelRanking(List<ScoredChunk> finalScoring,
			List<ScoredChunk> dense, List<ScoredChunk> sparse, boolean sparseOnly) {
		List<RankedItem> ranking = new ArrayList<>();
		for (ScoredChunk item : finalScoring) {
			ranking.add(new RankedItem(item.chunk(), item.score(),
					sparseOnly ? null : rankOf(dense, item.chunk().id()),
					sparseOnly ? rankOf(sparse, item.chunk().id()) : null));
		}
		return List.copyOf(ranking);
	}

	private static List<RankedItem> fusedRanking(List<ScoredChunk> fused,
			List<ScoredChunk> dense, List<ScoredChunk> sparse,
			List<ScoredChunk> densePool, List<ScoredChunk> sparsePool) {
		List<RankedItem> ranking = new ArrayList<>();
		for (ScoredChunk item : fused) {
			ranking.add(new RankedItem(item.chunk(), item.score(),
					densePool.stream().anyMatch(chunk -> chunk.chunk().id().equals(item.chunk().id()))
							? rankOf(dense, item.chunk().id()) : null,
					sparsePool.stream().anyMatch(chunk -> chunk.chunk().id().equals(item.chunk().id()))
							? rankOf(sparse, item.chunk().id()) : null));
		}
		return List.copyOf(ranking);
	}

	private static Integer rankOf(List<ScoredChunk> ranking, ChunkId id) {
		for (int index = 0; index < ranking.size(); index++) {
			if (ranking.get(index).chunk().id().equals(id)) {
				return index + 1;
			}
		}
		return null;
	}

	private static String chunkLabel(ChunkId id) {
		return id.documentId() + ":" + id.startOffset() + "-" + id.endOffset();
	}

	private static String chunkLabel(String documentId, int startOffset, int endOffset) {
		return documentId + ":" + startOffset + "-" + endOffset;
	}

	private static long elapsedMillis(long startedNanos) {
		return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
	}

	private static double percentile(List<Long> values, double percentile) {
		if (values.isEmpty()) {
			return 0;
		}
		List<Long> sorted = new ArrayList<>(values);
		sorted.sort(Long::compare);
		int index = (int) Math.ceil(percentile * sorted.size()) - 1;
		return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
	}

	private static double ratio(double numerator, double denominator) {
		return denominator == 0 ? 0 : numerator / denominator;
	}

	private static String requiredText(JsonNode node, String field) {
		String value = node.path(field).asText();
		if (value == null || value.isBlank()) {
			throw new IllegalArgumentException("Missing required field: " + field);
		}
		return value;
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

	private static byte[] resource(String name) throws Exception {
		try (InputStream input = AdvancedRagLocalEmbeddingTests.class.getResourceAsStream(name)) {
			assertThat(input).isNotNull();
			return input.readAllBytes();
		}
	}

	private static String sha256(byte[] bytes) throws Exception {
		byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
		return HexFormat.of().formatHex(digest);
	}

	private static final ObjectMapper MAPPER = new ObjectMapper();
	private static final Comparator<ScoredChunk> DENSE_ORDER =
			Comparator.comparingDouble(ScoredChunk::score)
				.reversed()
				.thenComparing(item -> item.chunk().id());

	@TestConfiguration
	static class EmbeddingWrapConfiguration {

		@Bean
		static org.springframework.beans.factory.config.BeanPostProcessor
				advancedRagStudyEmbeddingPostProcessor() {
			return new org.springframework.beans.factory.config.BeanPostProcessor() {
				@Override
				public Object postProcessAfterInitialization(Object bean, String beanName) {
					if (bean instanceof KnowledgeEmbeddingClient client
							&& !(bean instanceof AdvancedRagStudyEmbeddingClient)) {
						return new AdvancedRagStudyEmbeddingClient(client);
					}
					return bean;
				}
			};
		}
	}

	private record Dataset(List<Document> documents, List<Question> questions) {
	}

	private record Document(String id, String filename, String text, String textSha256) {
	}

	private record Question(String id, String category, String question, boolean answerable,
			List<RequiredFact> requiredFacts) {
	}

	private record Rules(double bm25K1, double bm25B, int rrfK, double denseWeight,
			double sparseWeight, List<Config> configs) {
	}

	private record Config(String id, String kind, String sparse, int candidateDepth,
			int finalTopK) {
	}

	private record DbChunk(String filename, UUID documentUuid, UUID versionUuid,
			UUID chunkUuid, int chunkIndex, String text, int startOffset, int endOffset,
			double score) {

		private String logicalDocumentId() {
			return filename.substring(0, filename.lastIndexOf('.'));
		}
	}

	private record RankedItem(ResearchChunk chunk, double score, Integer denseRank,
			Integer sparseRank) {
	}

	private record Outcome(Config config, int candidateRaw, int candidateUnique,
			List<RankedItem> finalRanking, Metrics metrics, Map<String, String> missReasons) {
	}

	private record DbIdentity(String role, String database, String superuser) {
	}

	private static final class Aggregate {

		private int answerableQuestions;
		private int noAnswerQuestions;
		private int requiredFacts;
		private int coveredFacts;
		private double factRecallSum;
		private int allEvidence;
		private int documentAnyHit;
		private double documentMrrSum;
		private double ndcgSum;
		private int poolCoveredFacts;
		private int lossFacts;
		private int questionsWithLoss;
		private final Map<String, Integer> failureCounts = new LinkedHashMap<>();

		private void add(Question question, Outcome outcome) {
			if (!question.answerable()) {
				noAnswerQuestions++;
				return;
			}
			answerableQuestions++;
			Metrics metrics = outcome.metrics();
			requiredFacts += metrics.requiredFacts();
			coveredFacts += metrics.coveredFacts();
			factRecallSum += metrics.factRecall();
			if (metrics.factAllEvidence()) {
				allEvidence++;
			}
			if (metrics.documentAnyHit()) {
				documentAnyHit++;
			}
			documentMrrSum += metrics.documentMrr();
			ndcgSum += metrics.ndcg();
			poolCoveredFacts += metrics.poolCoveredFacts();
			lossFacts += metrics.candidateToContextLoss();
			if (metrics.candidateToContextLoss() > 0) {
				questionsWithLoss++;
			}
			for (String reason : outcome.missReasons().values()) {
				failureCounts.merge(reason, 1, Integer::sum);
			}
		}
	}
}
