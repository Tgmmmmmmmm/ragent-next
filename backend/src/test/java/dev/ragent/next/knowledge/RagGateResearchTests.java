package dev.ragent.next.knowledge;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.ragent.next.chat.RagEvidence;
import dev.ragent.next.chat.RagRetriever;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@EnabledIfEnvironmentVariable(named = "RAGENT_OLLAMA_EVAL_URL", matches = ".+")
@Timeout(900)
class RagGateResearchTests extends KnowledgeIntegrationTest {

	private static final int TOP_K = 5;
	private static final Duration TIMEOUT = Duration.ofSeconds(30);
	private static final String MODEL = "qwen3-embedding:0.6b";
	private static final String DIGEST =
			"ac6da0dfba84a81fdbfbaf330198c33cd77c4cdfc53e8bc50eb581914a15621d";
	private static final double LEXICAL_SCORE = 0.45;
	private static final double MIN_WEIGHTED_MATCHES = 1.0;
	private static final double MIN_COVERAGE = 0.50;
	private static final Pattern ENGLISH_TOKEN = Pattern.compile("[a-z0-9]{2,}");
	private static final Set<String> STOP_WORDS = Set.of(
			"a", "an", "and", "another", "are", "as", "at", "be", "been", "before", "but",
			"by", "can", "could", "did", "do", "does", "for", "from", "had", "has",
			"have", "how", "i", "if", "in", "is", "it", "may", "me", "my", "of",
			"on", "or", "our", "should", "so", "that", "the", "their", "them", "then",
			"there", "these", "they", "this", "to", "was", "we", "were", "what",
			"when", "where", "which", "who", "why", "will", "with", "would", "you",
			"your", "long", "take", "commit", "committed");
	private static final List<Strategy> STRATEGIES = List.of(
			new Strategy("current_gate", null, true),
			new Strategy("no_gate", null, false),
			new Strategy("similarity_0_3", 0.3, false),
			new Strategy("similarity_0_5", 0.5, false),
			new Strategy("similarity_0_7", 0.7, false),
			new Strategy("similarity_0_9", 0.9, false));

	@Autowired
	private KnowledgeSearchService search;

	@Autowired
	private RagRetriever retriever;

	@DynamicPropertySource
	static void realLocalRagProperties(DynamicPropertyRegistry registry) {
		String ollamaUrl = requiredEnvironment("RAGENT_OLLAMA_EVAL_URL");
		registry.add("app.knowledge.embedding.mode", () -> "ollama");
		registry.add("app.knowledge.embedding.base-url", () -> ollamaUrl);
		registry.add("app.knowledge.embedding.model", () -> MODEL);
		registry.add("app.knowledge.embedding.model-digest", () -> DIGEST);
		registry.add("app.knowledge.embedding.dimension", () -> 1024);
		registry.add("app.knowledge.embedding.timeout", () -> "30s");
		registry.add("app.knowledge.embedding.batch-size", () -> 4);
		registry.add("app.chat.mode", () -> "fake");
	}

	@Test
	void comparesObservedCalibrationAndIndependentDevelopmentSets() throws Exception {
		UUID accountId = createAccount("knowledge-f17-gate-research");
		ObjectNode output = objectMapper.createObjectNode();
		output.put("schemaVersion", 1);
		output.put("headSha", "46c4a0d4bac457d1fb5a5a630f0905a90ec45a29");
		output.put("datasetPolicy",
				"Observed and calibration sets may be rerun locally; sealed final set is read-only history.");
		ArrayNode datasets = output.putArray("datasets");
		evaluateDataset(accountId, "observed", "/rag/eval/synthetic-basic-v1.json", datasets);
		evaluateDataset(accountId, "calibration",
				"/rag/eval/f17-gate-calibration-v1.json", datasets);
		evaluateDataset(accountId, "development",
				"/rag/eval/f17-gate-research-dev-v1.json", datasets);

		Path report = Path.of(requiredEnvironment("RAGENT_GATE_RESEARCH_REPORT"));
		Files.createDirectories(report.getParent());
		Files.writeString(report,
				objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(output),
				StandardCharsets.UTF_8);
		System.out.println("RAG_GATE_RESEARCH_REPORT=" + report);
	}

	private void evaluateDataset(UUID accountId, String name, String resource, ArrayNode datasets)
			throws Exception {
		byte[] bytes = resourceBytes(resource);
		JsonNode dataset = objectMapper.readTree(bytes);
		UUID knowledgeBaseId = knowledge.create(accountId, "RAG gate research " + name).id();
		Map<String, UUID> documentIds = new LinkedHashMap<>();
		for (JsonNode document : dataset.path("documents")) {
			DocumentView uploaded = knowledge.upload(accountId, knowledgeBaseId,
					document.path("filename").asText(),
					document.path("text").asText().getBytes(StandardCharsets.UTF_8));
			awaitReady(accountId, knowledgeBaseId, uploaded.id());
			documentIds.put(document.path("id").asText(), uploaded.id());
		}
		Map<UUID, String> logicalIds = new HashMap<>();
		documentIds.forEach((logical, actual) -> logicalIds.put(actual, logical));

		Map<String, Metric> metrics = new LinkedHashMap<>();
		STRATEGIES.forEach(strategy -> metrics.put(strategy.name(), new Metric()));
		ArrayNode questions = objectMapper.createArrayNode();
		for (JsonNode question : dataset.path("questions")) {
			questions.add(evaluateQuestion(accountId, knowledgeBaseId, logicalIds, question, metrics));
		}

		ObjectNode datasetResult = datasets.addObject();
		datasetResult.put("name", name);
		datasetResult.put("resource", resource);
		datasetResult.put("sha256", sha256(bytes));
		datasetResult.put("documents", dataset.path("documents").size());
		datasetResult.put("questions", dataset.path("questions").size());
		ArrayNode strategyResults = datasetResult.putArray("strategies");
		metrics.forEach((strategy, metric) -> strategyResults.add(metric.toJson(strategy)));
		datasetResult.set("questionResults", questions);
	}

	private ObjectNode evaluateQuestion(UUID accountId, UUID knowledgeBaseId,
			Map<UUID, String> logicalIds, JsonNode question, Map<String, Metric> metrics) {
		String id = question.path("id").asText();
		String query = question.path("question").asText();
		boolean answerable = question.path("answerable").asBoolean();
		Set<String> expected = new HashSet<>();
		if (question.has("expectedDocumentIds")) {
			question.path("expectedDocumentIds").forEach(node -> expected.add(node.asText()));
		}
		else if (question.path("expectedDocumentId").isTextual()) {
			expected.add(question.path("expectedDocumentId").asText());
		}
		List<KnowledgeSearchHit> candidates = search.search(accountId, knowledgeBaseId,
				new KnowledgeSearchRequest(query, TOP_K), TIMEOUT);
		List<RagEvidence> actualGated = retriever.retrieve(accountId, knowledgeBaseId, query,
				TOP_K, TIMEOUT);
		GateContext gate = gateContext(query, candidates);
		List<KnowledgeSearchHit> calculatedCurrent = candidates.stream()
			.filter(hit -> gate.candidates().get(hit.chunkId()).passes())
			.toList();
		if (!ids(calculatedCurrent).equals(actualGated.stream().map(RagEvidence::chunkId).toList())) {
			throw new AssertionError("Research gate copy differs from product gate for " + id);
		}

		ObjectNode result = objectMapper.createObjectNode();
		result.put("id", id);
		result.put("category", question.path("category").asText());
		result.put("question", query);
		result.put("answerable", answerable);
		result.set("expectedDocumentIds", objectMapper.valueToTree(expected));
		if (question.has("expectedFacts")) {
			result.set("expectedFacts", question.path("expectedFacts"));
		}
		ArrayNode candidateResults = result.putArray("candidates");
		for (int index = 0; index < candidates.size(); index++) {
			KnowledgeSearchHit candidate = candidates.get(index);
			GateEvaluation gateEvaluation = gate.candidates().get(candidate.chunkId());
			ObjectNode item = candidateResults.addObject();
			item.put("rank", index + 1);
			item.put("logicalDocumentId",
					logicalIds.getOrDefault(candidate.documentId(), "unknown"));
			item.put("filename", candidate.filename());
			item.put("chunkId", candidate.chunkId().toString());
			item.put("score", candidate.score());
			item.put("matchedWeight", gateEvaluation.matchedWeight());
			item.put("coverage", gateEvaluation.coverage());
			item.put("currentGatePasses", gateEvaluation.passes());
			item.set("currentGateReasons", objectMapper.valueToTree(gateEvaluation.reasons()));
			item.put("text", candidate.text());
		}

		ObjectNode strategyResults = result.putObject("strategies");
		for (Strategy strategy : STRATEGIES) {
			List<KnowledgeSearchHit> retained = switch (strategy.name()) {
				case "current_gate" -> calculatedCurrent;
				case "no_gate" -> candidates;
				default -> candidates.stream()
					.filter(hit -> hit.score() >= strategy.threshold())
					.toList();
			};
			ObjectNode item = strategyResults.putObject(strategy.name());
			item.set("retained", retainedSummary(retained, logicalIds));
			item.put("retainedCount", retained.size());
			item.set("retainedContext", objectMapper.valueToTree(retained.stream()
				.map(hit -> hit.filename() + ": " + hit.text())
				.toList()));
			metrics.get(strategy.name()).accept(answerable, expected, retained, logicalIds, id);
		}
		return result;
	}

	private ArrayNode retainedSummary(List<KnowledgeSearchHit> retained,
			Map<UUID, String> logicalIds) {
		ArrayNode result = objectMapper.createArrayNode();
		for (int index = 0; index < retained.size(); index++) {
			KnowledgeSearchHit hit = retained.get(index);
			ObjectNode item = result.addObject();
			item.put("rank", index + 1);
			item.put("logicalDocumentId", logicalIds.getOrDefault(hit.documentId(), "unknown"));
			item.put("score", hit.score());
		}
		return result;
	}

	private GateContext gateContext(String query, List<KnowledgeSearchHit> candidates) {
		Set<String> queryTokens = tokens(query);
		Map<String, Integer> frequencies = new HashMap<>();
		for (KnowledgeSearchHit candidate : candidates) {
			for (String token : tokens(candidate.text())) {
				frequencies.merge(token, 1, Integer::sum);
			}
		}
		double queryWeight = tokenWeight(queryTokens, frequencies);
		Map<UUID, GateEvaluation> evaluations = new HashMap<>();
		for (KnowledgeSearchHit candidate : candidates) {
			Set<String> matched = new HashSet<>(queryTokens);
			matched.retainAll(tokens(candidate.text()));
			double matchedWeight = tokenWeight(matched, frequencies);
			double coverage = queryWeight == 0 ? 0 : matchedWeight / queryWeight;
			List<String> reasons = new ArrayList<>();
			if (candidate.score() < LEXICAL_SCORE) {
				reasons.add("similarity_below_0.45");
			}
			if (matchedWeight < MIN_WEIGHTED_MATCHES) {
				reasons.add("weighted_matches_below_1.0");
			}
			if (coverage < MIN_COVERAGE) {
				reasons.add("coverage_below_0.50");
			}
			evaluations.put(candidate.chunkId(), new GateEvaluation(candidate.score(),
					matchedWeight, coverage, reasons.isEmpty(), List.copyOf(reasons)));
		}
		return new GateContext(Map.copyOf(evaluations));
	}

	private static double tokenWeight(Set<String> tokens, Map<String, Integer> frequencies) {
		double weight = 0;
		for (String token : tokens) {
			int frequency = frequencies.getOrDefault(token, 1);
			weight += 1.0 / Math.max(1, frequency);
		}
		return weight;
	}

	private static Set<String> tokens(String value) {
		Set<String> tokens = new HashSet<>();
		Matcher words = ENGLISH_TOKEN.matcher(value.toLowerCase(Locale.ROOT));
		while (words.find()) {
			String rawToken = words.group();
			if (STOP_WORDS.contains(rawToken)) {
				continue;
			}
			String token = stem(rawToken);
			if (!STOP_WORDS.contains(token)) {
				tokens.add(token);
			}
		}
		String hanOnly = value.codePoints()
			.filter(codePoint -> Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN)
			.collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
			.toString();
		for (int index = 1; index < hanOnly.length(); index++) {
			tokens.add(hanOnly.substring(index - 1, index + 1));
		}
		return tokens;
	}

	private static String stem(String token) {
		if (token.length() > 4 && token.endsWith("ies")) {
			return token.substring(0, token.length() - 3) + "y";
		}
		if (token.length() > 4 && token.endsWith("ing")) {
			return token.substring(0, token.length() - 3);
		}
		if (token.length() > 3 && token.endsWith("ed")) {
			return token.substring(0, token.length() - 2);
		}
		if (token.length() > 3 && token.endsWith("es")) {
			return token.substring(0, token.length() - 2);
		}
		if (token.length() > 3 && token.endsWith("s")) {
			return token.substring(0, token.length() - 1);
		}
		return token;
	}

	private static List<UUID> ids(List<KnowledgeSearchHit> hits) {
		return hits.stream().map(KnowledgeSearchHit::chunkId).toList();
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
				throw new AssertionError("Research document failed: " + document.failureCode());
			}
			Thread.sleep(50);
		}
		throw new AssertionError("Research document did not become READY");
	}

	private byte[] resourceBytes(String resource) throws Exception {
		try (InputStream input = getClass().getResourceAsStream(resource)) {
			if (input == null) {
				throw new IllegalStateException("Missing resource " + resource);
			}
			return input.readAllBytes();
		}
	}

	private static String sha256(byte[] bytes) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
	}

	private static String requiredEnvironment(String name) {
		String value = System.getenv(name);
		if (value == null || value.isBlank()) {
			throw new IllegalStateException(name + " is required");
		}
		return value;
	}

	private record Strategy(String name, Double threshold, boolean currentGate) {
	}

	private record GateEvaluation(double score, double matchedWeight, double coverage,
			boolean passes, List<String> reasons) {
	}

	private record GateContext(Map<UUID, GateEvaluation> candidates) {
	}

	private static final class Metric {

		private int answerable;
		private int hits;
		private double reciprocalRank;
		private int crossDocument;
		private int crossDocumentFullRecall;
		private int noAnswer;
		private int noAnswerFiltered;
		private int retainedTotal;
		private final ArrayNode failures = new tools.jackson.databind.ObjectMapper().createArrayNode();

		void accept(boolean answerableQuestion, Set<String> expected,
				List<KnowledgeSearchHit> retained, Map<UUID, String> logicalIds, String id) {
			retainedTotal += retained.size();
			int rank = 0;
			for (int index = 0; index < retained.size(); index++) {
				if (expected.contains(logicalIds.getOrDefault(
						retained.get(index).documentId(), "unknown"))) {
					rank = index + 1;
					break;
				}
			}
			if (answerableQuestion) {
				answerable++;
				if (rank > 0) {
					reciprocalRank += 1.0 / rank;
				}
				Set<String> retainedDocuments = new HashSet<>();
				for (KnowledgeSearchHit hit : retained) {
					retainedDocuments.add(logicalIds.getOrDefault(hit.documentId(), "unknown"));
				}
				boolean hit = retainedDocuments.containsAll(expected);
				if (hit) {
					hits++;
				}
				if (expected.size() > 1) {
					crossDocument++;
					if (hit) {
						crossDocumentFullRecall++;
					}
				}
				if (!hit) {
					failures.add(id);
				}
			}
			else {
				noAnswer++;
				if (retained.isEmpty()) {
					noAnswerFiltered++;
				}
				else {
					failures.add(id);
				}
			}
		}

		ObjectNode toJson(String strategy) {
			ObjectNode result = new tools.jackson.databind.ObjectMapper().createObjectNode();
			result.put("strategy", strategy);
			result.put("answerable", answerable);
			result.put("hitAt5", answerable == 0 ? 0 : (double) hits / answerable);
			result.put("hitAt5Numerator", hits);
			result.put("mrrAt5", answerable == 0 ? 0 : reciprocalRank / answerable);
			result.put("crossDocument", crossDocument);
			result.put("crossDocumentFullRecallNumerator", crossDocumentFullRecall);
			result.put("crossDocumentFullRecall", crossDocument == 0
					? 0 : (double) crossDocumentFullRecall / crossDocument);
			result.put("noAnswer", noAnswer);
			result.put("noAnswerFilteredNumerator", noAnswerFiltered);
			result.put("noAnswerFilterRate", noAnswer == 0
					? 0 : (double) noAnswerFiltered / noAnswer);
			result.put("averageRetained", answerable + noAnswer == 0
					? 0 : (double) retainedTotal / (answerable + noAnswer));
			result.set("failureCases", failures);
			return result;
		}
	}
}
