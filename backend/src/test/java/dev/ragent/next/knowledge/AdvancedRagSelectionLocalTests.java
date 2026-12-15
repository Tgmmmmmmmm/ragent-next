package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import dev.ragent.next.knowledge.AdvancedRagEvaluation.Metrics;
import dev.ragent.next.knowledge.AdvancedRagSelectionStudy.Config;
import dev.ragent.next.knowledge.AdvancedRagSelectionStudy.Fact;
import dev.ragent.next.knowledge.AdvancedRagSelectionStudy.Fixture;
import dev.ragent.next.knowledge.AdvancedRagSelectionStudy.Outcome;
import dev.ragent.next.knowledge.AdvancedRagSelectionStudy.Promotion;
import dev.ragent.next.knowledge.AdvancedRagSelectionStudy.Question;
import dev.ragent.next.knowledge.AdvancedRagSelectionStudy.QuestionEvaluation;
import dev.ragent.next.knowledge.AdvancedRagSelectionStudy.RankedCandidate;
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
		@EnabledIfEnvironmentVariable(named = "RAGENT_F18_C_ENABLED", matches = "true"),
		@EnabledIfEnvironmentVariable(named = "RAGENT_F18_C_MODE", matches = "REAL_LOCAL"),
		@EnabledIfEnvironmentVariable(named = "RAGENT_OLLAMA_EVAL_URL", matches = ".+")
})
@Timeout(1800)
@SpringBootTest
@ActiveProfiles("test")
@Import(AdvancedRagSelectionLocalTests.EmbeddingWrapConfiguration.class)
class AdvancedRagSelectionLocalTests {

	private static final String BASE_SHA = "4a5c9e2e5dbe8c986bbaf6adf1518a2b193778e6";
	private static final ObjectMapper MAPPER = new ObjectMapper();
	private static final Comparator<ScoredChunk> DENSE_ORDER =
			Comparator.comparingDouble(ScoredChunk::score)
				.reversed()
				.thenComparing(item -> item.chunk().id());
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
		registry.add("app.knowledge.embedding.model", () -> AdvancedRagSelectionStudy.MODEL);
		registry.add("app.knowledge.embedding.model-digest",
				() -> AdvancedRagSelectionStudy.MODEL_DIGEST);
		registry.add("app.knowledge.embedding.dimension",
				() -> Integer.toString(AdvancedRagSelectionStudy.DIMENSIONS));
		registry.add("app.knowledge.embedding.timeout", () -> "30s");
		registry.add("app.knowledge.embedding.batch-size",
				() -> Integer.toString(AdvancedRagSelectionStudy.BATCH_SIZE));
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
	void executesFixedSelectionStudyOnceUnderTheEmbeddingBudget() throws Exception {
		ObjectNode report = MAPPER.createObjectNode();
		report.put("schemaVersion", 1);
		report.put("study", "F-18 checkpoint C Selection v1.1");
		report.put("status", "IN_PROGRESS");
		report.put("baseCommit", BASE_SHA);
		report.put("sourceCommit", requiredEnvironment("RAGENT_F18_SOURCE_COMMIT"));
		report.put("sourceTree", requiredEnvironment("RAGENT_F18_SOURCE_TREE"));
		report.put("command", environmentOrDefault("RAGENT_F18_COMMAND",
				".\\mvnw.cmd -q -Dtest=AdvancedRagSelectionLocalTests test"));
		report.put("datasetSha256", AdvancedRagSelectionStudy.DATASET_SHA256);
		report.put("executionRulesSha256",
				AdvancedRagSelectionStudy.EXECUTION_RULES_SHA256);
		try {
			runStudy(report);
			report.put("status", "REAL_LOCAL_COMPLETED");
			report.put("f18Status", "IN_PROGRESS");
			report.put("f19Status", "NOT_STARTED");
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
		Fixture fixture = AdvancedRagSelectionStudy.load();
		AdvancedRagStudyEmbeddingClient study = studyClient();
		study.registerQueries(fixture.questions()
			.stream()
			.map(Question::question)
			.toList());
		assertThat(study.identity().provider()).isEqualTo("ollama");
		assertThat(study.identity().model()).isEqualTo(AdvancedRagSelectionStudy.MODEL);
		assertThat(study.identity().digest())
			.isEqualTo(AdvancedRagSelectionStudy.MODEL_DIGEST);
		assertThat(study.identity().dimension())
			.isEqualTo(AdvancedRagSelectionStudy.DIMENSIONS);
		assertThat(study.identity().inputStrategy())
			.isEqualTo("exact-unicode-text-no-truncate-v1");

		AdvancedRagHttpBudgetProxy.Snapshot before = proxy().snapshot();
		assertThat(before.tagsAttempts()).isEqualTo(1);
		assertThat(before.tagsSucceeded()).isEqualTo(1);
		assertThat(before.embedAttempts()).isZero();
		assertThat(before.embedBeforeVerifiedTags()).isFalse();

		String probeQuery = fixture.questions()
			.stream()
			.filter(question -> question.id().equals("s01"))
			.findFirst()
			.orElseThrow()
			.question();
		long coldNanos = elapsedNanos(
				() -> study.probeDirect(probeQuery, Instant.now().plusSeconds(30)));
		long hotNanos = elapsedNanos(
				() -> study.probeDirect(probeQuery, Instant.now().plusSeconds(30)));
		assertThat(proxy().snapshot().embedAttempts()).isEqualTo(2);
		assertThat(proxy().snapshot().firstEmbedAfterVerifiedTags()).isTrue();

		UUID accountId = createAccount();
		UUID knowledgeBaseId = knowledge.create(accountId, "F-18 C selection v1.1").id();
		ArrayNode documentResults = report.putArray("documents");
		for (AdvancedRagSelectionStudy.Document document : fixture.documents().values()) {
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
		assertThat(proxy().snapshot().embedAttempts()).isEqualTo(32);

		List<DbChunk> chunks = loadChunks(accountId, knowledgeBaseId, study.identity(), null);
		validateChunkSet(fixture, chunks);
		Map<UUID, DbChunk> byChunkUuid = new LinkedHashMap<>();
		for (DbChunk chunk : chunks) {
			byChunkUuid.put(chunk.chunkUuid(), chunk);
		}
		List<ResearchChunk> corpus = chunks.stream()
			.map(chunk -> new ResearchChunk(
					new ChunkId(chunk.logicalDocumentId(), chunk.startOffset(),
							chunk.endOffset()),
					chunk.text()))
			.sorted(Comparator.comparing(ResearchChunk::id))
			.toList();
		assertThat(corpus).hasSize(46);

		ArrayNode questionResults = report.putArray("questions");
		List<Long> fullProductionSearchNanos = new ArrayList<>();
		List<Long> bm25ExtraNanos = new ArrayList<>();
		List<Long> rrfExtraNanos = new ArrayList<>();
		List<QuestionEvaluation> evaluations = new ArrayList<>();
		for (Question question : fixture.questions()) {
			AdvancedRagStudyEmbeddingClient.Snapshot logicalBefore = study.snapshot();
			int proxyBefore = proxy().snapshot().embedAttempts();
			long searchNanos;
			List<KnowledgeSearchHit> productionHits;
			long searchStarted = System.nanoTime();
			productionHits = search.search(accountId, knowledgeBaseId,
					new KnowledgeSearchRequest(question.question(), 5), Duration.ofSeconds(30));
			searchNanos = System.nanoTime() - searchStarted;
			AdvancedRagStudyEmbeddingClient.Snapshot afterSearch = study.snapshot();
			assertThat(proxy().snapshot().embedAttempts()).isEqualTo(proxyBefore + 1);
			assertThat(afterSearch.queryPhysicalEmbeds())
				.isEqualTo(logicalBefore.queryPhysicalEmbeds() + 1);
			assertThat(afterSearch.queryCacheHits())
				.isEqualTo(logicalBefore.queryCacheHits());
			fullProductionSearchNanos.add(searchNanos);
			assertThat(productionHits).hasSize(5);

			KnowledgeEmbeddingClient.EmbeddingResult cached = study.embed(
					List.of(question.question()), Instant.now().plusSeconds(30));
			assertThat(cached.vectors()).hasSize(1);
			assertThat(cached.vectors().getFirst())
				.hasSize(AdvancedRagSelectionStudy.DIMENSIONS);
			AdvancedRagStudyEmbeddingClient.Snapshot afterCacheHit = study.snapshot();
			assertThat(afterCacheHit.queryCacheHits())
				.isEqualTo(logicalBefore.queryCacheHits() + 1);
			assertThat(afterCacheHit.queryPhysicalEmbeds())
				.isEqualTo(logicalBefore.queryPhysicalEmbeds() + 1);
			assertThat(proxy().snapshot().embedAttempts()).isEqualTo(proxyBefore + 1);

			List<DbChunk> scored = loadChunks(accountId, knowledgeBaseId, study.identity(),
					cached.vectors().getFirst());
			List<ScoredChunk> denseSorted = scored.stream()
				.map(row -> new ScoredChunk(new ResearchChunk(
						new ChunkId(row.logicalDocumentId(), row.startOffset(),
								row.endOffset()), row.text()), row.score()))
				.sorted(DENSE_ORDER)
				.toList();
			assertThat(denseSorted).hasSize(46);
			assertThat(productionHits.stream()
				.map(hit -> byChunkUuid.get(hit.chunkId()))
				.map(row -> chunkLabel(row.logicalDocumentId(), row.startOffset(),
						row.endOffset()))
				.toList()).containsExactlyElementsOf(denseSorted.subList(0, 5).stream()
					.map(item -> chunkLabel(item.chunk().id()))
					.toList());

			AdvancedRagSelectionStudy.Evaluation evaluation =
					AdvancedRagSelectionStudy.evaluate(fixture, question, denseSorted);
			evaluations.add(new QuestionEvaluation(question, evaluation));
			bm25ExtraNanos.add(evaluation.bm25Nanos());
			rrfExtraNanos.add(evaluation.rrfNanos());
			addQuestionResult(questionResults, question, denseSorted, productionHits,
					byChunkUuid, searchNanos, evaluation);
		}

		AdvancedRagHttpBudgetProxy.Snapshot calls = proxy().snapshot();
		AdvancedRagStudyEmbeddingClient.Snapshot logical = study.snapshot();
		assertThat(calls.embedAttempts())
			.isEqualTo(AdvancedRagSelectionStudy.MAX_EMBED_REQUESTS);
		assertThat(calls.embedForwarded())
			.isEqualTo(AdvancedRagSelectionStudy.MAX_EMBED_REQUESTS);
		assertThat(calls.embedRejected()).isZero();
		assertThat(calls.tagsAttempts()).isEqualTo(1);
		assertThat(calls.tagsSucceeded()).isEqualTo(1);
		assertThat(calls.unexpectedRequests()).isZero();
		assertThat(calls.embedBeforeVerifiedTags()).isFalse();
		assertThat(calls.firstEmbedAfterVerifiedTags()).isTrue();
		assertThat(calls.observedModelName())
			.isEqualTo(AdvancedRagSelectionStudy.MODEL);
		assertThat(calls.observedModelDigest())
			.isEqualTo(AdvancedRagSelectionStudy.MODEL_DIGEST);
		assertThat(logical.queryPhysicalEmbeds()).isEqualTo(40);
		assertThat(logical.queryCacheHits()).isEqualTo(40);
		assertThat(logical.directProbes()).isEqualTo(2);
		assertThat(logical.delegateCalls()).isEqualTo(72);

		ObjectNode accounting = report.putObject("callAccounting");
		accounting.put("maxEmbedRequests", AdvancedRagSelectionStudy.MAX_EMBED_REQUESTS);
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
		accounting.put("ingestionEmbeds", 30);
		accounting.put("coldHotProbes", 2);
		accounting.put("selectionQueries", 40);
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
		latency.put("coldProbeMs", nanosToMillis(coldNanos));
		latency.put("hotProbeMs", nanosToMillis(hotNanos));
		addLatency(latency, "uncachedProductionSearch", fullProductionSearchNanos);
		addLatency(latency, "bm25ExtraCompute", bm25ExtraNanos);
		addLatency(latency, "rrfExtraCompute", rrfExtraNanos);
		latency.put("bm25AndRrfAreOfflineCandidateCosts", true);
		latency.put("queryVectorReusedWithoutReembedding", true);

		ObjectNode captures = report.putObject("capture");
		captures.put("modelIdentityVerifiedBeforeAnyEmbed",
				calls.firstEmbedAfterVerifiedTags());
		captures.put("queryEmbeddingReuse", logical.queryCacheHits() == 40
				&& logical.queryPhysicalEmbeds() == 40);
		captures.put("productionSearchTimedOnFirstUncachedEmbedding", true);
		captures.put("denseRealOllama", true);
		captures.put("syntheticDenseUsed", false);
		captures.put("holdoutRead", false);
		captures.put("generationModelCalled", false);
		captures.put("liveKeyOrGrantUsed", false);
		captures.put("f19Started", false);

		DatabaseIdentity databaseIdentity = databaseIdentity();
		assertThat(databaseIdentity.role()).isEqualTo("ragent_f18");
		assertThat(databaseIdentity.database()).isEqualTo("ragent_f18");
		assertThat(databaseIdentity.superuser()).isIn("off", "false");
		assertThat(schemaVersion()).isEqualTo("8");
		ObjectNode database = report.putObject("database");
		database.put("database", databaseIdentity.database());
		database.put("role", databaseIdentity.role());
		database.put("superuser", databaseIdentity.superuser());
		database.put("flywaySchemaVersion", schemaVersion());
		database.put("syntheticDocuments", 30);
		database.put("legalChunks", chunks.size());
		database.put("candidateRowsWithModelIdentity", chunks.size());
		database.put("independentDatabase", true);

		Promotion promotion = AdvancedRagSelectionStudy.promote(fixture, evaluations);
		report.set("configSummaries", configSummaries(fixture, evaluations));
		report.set("promotion", promotionNode(promotion));
		report.set("notRun", notRun());
	}

	private void addQuestionResult(ArrayNode questionResults, Question question,
			List<ScoredChunk> denseSorted, List<KnowledgeSearchHit> productionHits,
			Map<UUID, DbChunk> byChunkUuid, long searchNanos,
			AdvancedRagSelectionStudy.Evaluation evaluation) {
		ObjectNode node = questionResults.addObject();
		node.put("id", question.id());
		node.put("category", question.category());
		node.put("difficulty", question.difficulty());
		node.put("language", question.language());
		node.put("question", question.question());
		node.put("answerable", question.answerable());
		node.put("groundTruth", question.groundTruth());
		node.put("productionSearchUncachedNanos", searchNanos);
		node.put("productionSearchUncachedMs", nanosToMillis(searchNanos));
		node.put("bm25ExtraComputeNanos", evaluation.bm25Nanos());
		node.put("bm25ExtraComputeMs", nanosToMillis(evaluation.bm25Nanos()));
		node.put("rrfExtraComputeNanos", evaluation.rrfNanos());
		node.put("rrfExtraComputeMs", nanosToMillis(evaluation.rrfNanos()));
		ArrayNode production = node.putArray("productionExp07Top5");
		for (int index = 0; index < productionHits.size(); index++) {
			KnowledgeSearchHit hit = productionHits.get(index);
			DbChunk row = byChunkUuid.get(hit.chunkId());
			ObjectNode item = production.addObject();
			item.put("rank", index + 1);
			item.put("chunkId", chunkLabel(row.logicalDocumentId(), row.startOffset(),
					row.endOffset()));
			item.put("score", hit.score());
		}
		ArrayNode dense = node.putArray("denseCandidatesTop20");
		for (int index = 0; index < Math.min(20, denseSorted.size()); index++) {
			ScoredChunk candidate = denseSorted.get(index);
			ObjectNode item = dense.addObject();
			item.put("rank", index + 1);
			item.put("chunkId", chunkLabel(candidate.chunk().id()));
			item.put("score", candidate.score());
		}
		ArrayNode configs = node.putArray("configs");
		for (String configId : evaluation.outcomesByConfig().keySet()
			.stream()
			.sorted()
			.toList()) {
			Outcome outcome = evaluation.outcomesByConfig().get(configId);
			Config config = outcome.config();
			ObjectNode configNode = configs.addObject();
			configNode.put("id", config.id());
			configNode.put("kind", config.kind());
			configNode.put("finalTopK", config.finalTopK());
			configNode.put("candidateRawEntries", outcome.candidateRaw());
			configNode.put("candidateUniqueChunks", outcome.candidateUnique());
			configNode.put("finalSize", outcome.finalRanking().size());
			ArrayNode ranking = configNode.putArray("finalRanking");
			for (int index = 0; index < outcome.finalRanking().size(); index++) {
				RankedCandidate item = outcome.finalRanking().get(index);
				ObjectNode rank = ranking.addObject();
				rank.put("rank", index + 1);
				rank.put("chunkId", chunkLabel(item.chunk().id()));
				rank.put("score", item.score());
				if (item.denseRank() != null) {
					rank.put("denseRank", item.denseRank());
				}
				if (item.bm25Rank() != null) {
					rank.put("bm25Rank", item.bm25Rank());
				}
			}
			if (outcome.metrics() != null) {
				Metrics metrics = outcome.metrics();
				ObjectNode metricsNode = configNode.putObject("metrics");
				metricsNode.put("documentAnyHit", metrics.documentAnyHit());
				metricsNode.put("documentMrr", metrics.documentMrr());
				metricsNode.put("requiredFacts", metrics.requiredFacts());
				metricsNode.put("coveredFacts", metrics.coveredFacts());
				metricsNode.put("factRecall", metrics.factRecall());
				metricsNode.put("factAllEvidence", metrics.factAllEvidence());
				metricsNode.put("ndcgAt5", metrics.ndcg());
				metricsNode.put("candidatePoolCoveredFacts",
						metrics.poolCoveredFacts());
				metricsNode.put("candidateToContextLoss",
						metrics.candidateToContextLoss());
				ArrayNode covered = metricsNode.putArray("coveredFactIds");
				metrics.coveredFactIds().forEach(covered::add);
				ArrayNode missed = metricsNode.putArray("missedFactIds");
				metrics.missedFactIds().forEach(missed::add);
				ObjectNode missReasons = configNode.putObject("missReasons");
				outcome.missReasons().forEach(missReasons::put);
			}
			else {
				configNode.put("metrics", "NOT_APPLICABLE_NO_GOLD");
				configNode.put("actualRefusal", "NOT_RUN_NO_MODEL");
			}
		}
	}

	private ArrayNode configSummaries(Fixture fixture,
			List<QuestionEvaluation> evaluations) {
		ArrayNode summaries = MAPPER.createArrayNode();
		for (Config config : fixture.rules().configs()) {
			int answerable = 0;
			int required = 0;
			int covered = 0;
			int allEvidence = 0;
			int anyHit = 0;
			double mrr = 0;
			double ndcg = 0;
			int loss = 0;
			for (QuestionEvaluation evaluation : evaluations) {
				if (!evaluation.question().answerable()) {
					continue;
				}
				Metrics metrics = evaluation.candidate(config.id()).metrics();
				answerable++;
				required += metrics.requiredFacts();
				covered += metrics.coveredFacts();
				allEvidence += metrics.factAllEvidence() ? 1 : 0;
				anyHit += metrics.documentAnyHit() ? 1 : 0;
				mrr += metrics.documentMrr();
				ndcg += metrics.ndcg();
				loss += metrics.candidateToContextLoss();
			}
			ObjectNode node = summaries.addObject();
			node.put("id", config.id());
			node.put("kind", config.kind());
			node.put("finalTopK", config.finalTopK());
			ObjectNode metrics = node.putObject("metrics");
			metrics.put("answerableQuestions", answerable);
			metrics.put("requiredFacts", required);
			metrics.put("coveredFacts", covered);
			metrics.put("factRecallMicro", ratio(covered, required));
			metrics.put("allEvidence", allEvidence);
			metrics.put("allEvidenceRate", ratio(allEvidence, answerable));
			metrics.put("documentAnyHit", anyHit);
			metrics.put("documentMrrAt5", ratio(mrr, answerable));
			metrics.put("ndcgAt5", ratio(ndcg, answerable));
			metrics.put("candidateToContextLossFacts", loss);
			metrics.put("noAnswerActualRefusal", "NOT_RUN_NO_MODEL");
		}
		return summaries;
	}

	private static ObjectNode promotionNode(Promotion promotion) {
		ObjectNode node = MAPPER.createObjectNode();
		node.put("denseSaturated", promotion.denseSaturated());
		node.put("baselineAllEvidence", promotion.baselineAllEvidence());
		node.put("baselineCoveredFacts", promotion.baselineCoveredFacts());
		node.put("hybridCoverageAdvantage", promotion.hybridCoverageAdvantage());
		node.put("decision", promotion.decision());
		ObjectNode gates = node.putObject("candidateGates");
		promotion.gates().forEach((id, gate) -> {
			ObjectNode item = gates.putObject(id);
			item.put("passed", gate.passed());
			item.put("restoredIncomplete", gate.restoredIncomplete());
			item.put("baselineAllEvidence", gate.baselineAllEvidence());
			item.put("candidateAllEvidence", gate.candidateAllEvidence());
			item.put("baselineCoveredFacts", gate.baselineCoveredFacts());
			item.put("candidateCoveredFacts", gate.candidateCoveredFacts());
			item.put("newBasicFailures", gate.newBasicFailures());
			item.put("newCriticalFactLosses", gate.newCriticalFactLosses());
		});
		return node;
	}

	private void validateChunkSet(Fixture fixture, List<DbChunk> chunks) {
		Map<String, String> expected = new LinkedHashMap<>();
		for (ResearchChunk chunk : fixture.corpus()) {
			expected.put(chunkLabel(chunk.id()), chunk.text());
		}
		Map<String, String> actual = new LinkedHashMap<>();
		for (DbChunk chunk : chunks) {
			actual.put(chunkLabel(chunk.logicalDocumentId(), chunk.startOffset(),
					chunk.endOffset()), chunk.text());
		}
		assertThat(actual).isEqualTo(expected);
		assertThat(chunks).hasSize(46);
	}

	private List<DbChunk> loadChunks(UUID accountId, UUID knowledgeBaseId,
			KnowledgeEmbeddingClient.Identity identity, float[] queryVector) {
		String vector = queryVector == null ? null : KnowledgeVectors.literal(queryVector);
		String score = vector == null ? "0.0"
				: "1 - (c.embedding <=> cast(:embedding as vector))";
		String order = vector == null ? "order by d.filename, c.chunk_index"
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
		if (vector != null) {
			spec = spec.param("embedding", vector);
		}
		return spec.query((rs, row) -> new DbChunk(
				rs.getString("filename"), rs.getObject("document_id", UUID.class),
				rs.getObject("version_id", UUID.class), rs.getObject("chunk_id", UUID.class),
				rs.getInt("chunk_index"), rs.getString("content_text"),
				rs.getInt("start_offset"), rs.getInt("end_offset"), rs.getDouble("score")))
			.list();
	}

	private AdvancedRagStudyEmbeddingClient studyClient() {
		if (!(embeddingClient instanceof AdvancedRagStudyEmbeddingClient study)) {
			throw new IllegalStateException("Study embedding wrapper was not installed");
		}
		return study;
	}

	private static AdvancedRagHttpBudgetProxy proxy() {
		if (proxy == null) {
			synchronized (AdvancedRagSelectionLocalTests.class) {
				if (proxy == null) {
					proxy = new AdvancedRagHttpBudgetProxy(
							URI.create(requiredEnvironment("RAGENT_OLLAMA_EVAL_URL")),
							AdvancedRagSelectionStudy.MAX_EMBED_REQUESTS,
							AdvancedRagSelectionStudy.MAX_TAGS_REQUESTS,
							AdvancedRagSelectionStudy.MODEL);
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
			.param("username", "f18-c-" + id.toString().substring(0, 8))
			.param("hash", passwordEncoder.encode("synthetic-f18-c-password"))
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
				throw new AssertionError("F-18 C document did not become READY: "
						+ document.failureCode());
			}
			Thread.sleep(50);
		}
		throw new AssertionError("F-18 C document did not become READY within 120 seconds");
	}

	private String schemaVersion() {
		return jdbc.sql("""
				select version from flyway_schema_history
				order by installed_rank desc limit 1
				""").query(String.class).single();
	}

	private DatabaseIdentity databaseIdentity() {
		return jdbc.sql("""
				select current_user as role_name,
					current_database() as database_name,
					current_setting('is_superuser') as superuser
				""")
			.query((rs, row) -> new DatabaseIdentity(rs.getString("role_name"),
					rs.getString("database_name"), rs.getString("superuser")))
			.single();
	}

	private static void addLatency(ObjectNode latency, String name, List<Long> nanos) {
		ObjectNode node = latency.putObject(name);
		node.put("count", nanos.size());
		node.put("totalNanos", nanos.stream().mapToLong(Long::longValue).sum());
		node.put("totalMs", nanos.stream().mapToLong(Long::longValue).sum() / 1_000_000.0);
		node.put("p50Ms", percentile(nanos, 0.50));
		node.put("p95Ms", percentile(nanos, 0.95));
		ArrayNode samples = node.putArray("samplesNanos");
		nanos.forEach(samples::add);
	}

	private static double percentile(List<Long> values, double percentile) {
		if (values.isEmpty()) {
			return 0;
		}
		List<Long> sorted = new ArrayList<>(values);
		sorted.sort(Long::compare);
		int index = (int) Math.ceil(percentile * sorted.size()) - 1;
		return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1))) / 1_000_000.0;
	}

	private static long elapsedNanos(ThrowingRunnable runnable) throws Exception {
		long started = System.nanoTime();
		runnable.run();
		return System.nanoTime() - started;
	}

	private static double nanosToMillis(long nanos) {
		return nanos / 1_000_000.0;
	}

	private static double ratio(double numerator, double denominator) {
		return denominator == 0 ? 0 : numerator / denominator;
	}

	private static String chunkLabel(ChunkId id) {
		return chunkLabel(id.documentId(), id.startOffset(), id.endOffset());
	}

	private static String chunkLabel(String documentId, int startOffset, int endOffset) {
		return documentId + ":" + startOffset + "-" + endOffset;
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
		String path = System.getenv("RAGENT_F18_C_REPORT");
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

	private static long elapsedMillis(long startedNanos) {
		return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
	}

	private record DbChunk(String filename, UUID documentUuid, UUID versionUuid,
			UUID chunkUuid, int chunkIndex, String text, int startOffset, int endOffset,
			double score) {

		private String logicalDocumentId() {
			return filename.substring(0, filename.lastIndexOf('.'));
		}
	}

	private record DatabaseIdentity(String role, String database, String superuser) {
	}

	@FunctionalInterface
	private interface ThrowingRunnable {

		void run() throws Exception;
	}

	@TestConfiguration
	static class EmbeddingWrapConfiguration {

		@Bean
		static org.springframework.beans.factory.config.BeanPostProcessor
				advancedRagSelectionEmbeddingPostProcessor() {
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
}
