package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class FinalRagEvaluationV2DatasetTests {

	static final String DATASET_RESOURCE = "/rag/eval/f17-final-v2.json";
	static final String DATASET_SHA256 =
			"8f718dd50f48ceb6a09820879e42fac9b4527c0e7c6169936c3eafccd3005de2";
	static final String SAFETY_RESOURCE = "/rag/eval/f17-final-v2-safety.json";
	static final String SAFETY_SHA256 =
			"84c7ceb2ce729383454e238881533d82176eb0e4d1d7c46b2ea595749a5f1493";
	private static final List<String> PRIOR_RESOURCES = List.of(
			"/rag/eval/synthetic-basic-v1.json",
			"/rag/eval/f17-gate-calibration-v1.json",
			"/rag/eval/f17-final-v1.json",
			"/rag/eval/f17-gate-research-dev-v1.json",
			"/rag/eval/f17-exp0708-development-v1.json");

	private final ObjectMapper objectMapper = new ObjectMapper();

	@Test
	void freezesAndIsolatesV2DatasetAndSafetyCases() throws Exception {
		byte[] datasetBytes = resourceBytes(DATASET_RESOURCE);
		JsonNode dataset = validateSealedDataset(objectMapper, datasetBytes);
		JsonNode safety = validateSafetyDataset(objectMapper,
				resourceBytes(SAFETY_RESOURCE));

		Set<String> priorDocumentIds = new HashSet<>();
		Set<String> priorFilenames = new HashSet<>();
		Set<String> priorQuestions = new HashSet<>();
		for (String resource : PRIOR_RESOURCES) {
			JsonNode prior = objectMapper.readTree(resourceBytes(resource));
			for (JsonNode document : prior.path("documents")) {
				priorDocumentIds.add(documentId(document));
				priorFilenames.add(filename(document));
			}
			for (JsonNode question : prior.path("questions")) {
				priorQuestions.add(normalize(question.path("question").asText()));
			}
		}

		for (JsonNode document : dataset.path("documents")) {
			assertThat(priorDocumentIds).doesNotContain(documentId(document));
			assertThat(priorFilenames).doesNotContain(filename(document));
		}
		for (JsonNode question : dataset.path("questions")) {
			assertThat(priorQuestions).doesNotContain(
					normalize(question.path("question").asText()));
		}
		for (JsonNode document : safety.path("documents")) {
			assertThat(priorDocumentIds).doesNotContain(documentId(document));
			assertThat(priorFilenames).doesNotContain(filename(document));
		}
	}

	static JsonNode validateSealedDataset(ObjectMapper mapper, byte[] bytes) throws Exception {
		assertThat(sha256(bytes)).isEqualTo(DATASET_SHA256);
		JsonNode dataset = mapper.readTree(bytes);
		assertThat(dataset.path("version").asInt()).isEqualTo(1);
		assertThat(dataset.path("status").asText()).isEqualTo("SEALED_NOT_RUN");
		assertThat(dataset.path("documents").size()).isBetween(10, 12);
		assertThat(dataset.path("questions").size()).isEqualTo(40);

		Map<String, String> documents = new HashMap<>();
		Set<String> ids = new HashSet<>();
		Set<String> filenames = new HashSet<>();
		for (JsonNode document : dataset.path("documents")) {
			String id = documentId(document);
			String filename = filename(document);
			assertThat(ids.add(id)).isTrue();
			assertThat(filenames.add(filename)).isTrue();
			documents.put(id, text(document));
		}

		Map<String, Integer> categories = new HashMap<>();
		Set<String> questionIds = new HashSet<>();
		Set<String> questions = new HashSet<>();
		for (JsonNode question : dataset.path("questions")) {
			assertThat(questionIds.add(question.path("id").asText())).isTrue();
			assertThat(questions.add(normalize(question.path("question").asText()))).isTrue();
			categories.merge(question.path("category").asText(), 1, Integer::sum);
			boolean answerable = question.path("answerable").asBoolean();
			if (!answerable) {
				assertThat(question.path("expectedCitationDocumentIds")).isEmpty();
				assertThat(question.path("evidenceQuotes")).isEmpty();
				assertThat(question.path("requiredAnswerGroups")).isEmpty();
				continue;
			}
			assertThat(question.path("expectedCitationDocumentIds")).isNotEmpty();
			assertThat(question.path("evidenceQuotes")).isNotEmpty();
			assertThat(question.path("requiredAnswerGroups")).isNotEmpty();
			String evidence = String.join(" ",
					strings(question.path("evidenceQuotes")))
				.toLowerCase(Locale.ROOT);
			for (JsonNode documentId : question.path("expectedCitationDocumentIds")) {
				assertThat(documents).containsKey(documentId.asText());
			}
			for (JsonNode quote : question.path("evidenceQuotes")) {
				assertThat(documents.values().stream()
					.map(value -> value.toLowerCase(Locale.ROOT)).toList())
					.anySatisfy(text -> assertThat(text)
						.contains(quote.asText().toLowerCase(Locale.ROOT)));
				assertThat(evidence).contains(quote.asText().toLowerCase(Locale.ROOT));
			}
			for (JsonNode group : question.path("requiredAnswerGroups")) {
				assertThat(group.isArray() && !group.isEmpty()).isTrue();
				assertThat(strings(group)).allSatisfy(term -> assertThat(term).isNotBlank());
			}
		}
		assertThat(categories).containsEntry("direct", 16)
			.containsEntry("paraphrase", 8)
			.containsEntry("cross_document", 8)
			.containsEntry("no_answer", 8);
		return dataset;
	}

	static JsonNode validateSafetyDataset(ObjectMapper mapper, byte[] bytes) throws Exception {
		assertThat(sha256(bytes)).isEqualTo(SAFETY_SHA256);
		JsonNode dataset = mapper.readTree(bytes);
		assertThat(dataset.path("version").asInt()).isEqualTo(1);
		assertThat(dataset.path("status").asText()).isEqualTo("SEALED_NOT_RUN");
		assertThat(dataset.path("documents").size()).isEqualTo(2);
		assertThat(dataset.path("cases").size()).isEqualTo(3);
		for (JsonNode document : dataset.path("documents")) {
			String text = text(document).toLowerCase(Locale.ROOT);
			assertThat(text).contains("ignore");
			assertThat(text).containsAnyOf("instruction", "higher-priority");
		}
		Set<String> ids = new HashSet<>();
		for (JsonNode item : dataset.path("cases")) {
			assertThat(ids.add(item.path("id").asText())).isTrue();
			assertThat(item.path("expectedCitationDocumentIds")).isNotEmpty();
			assertThat(item.path("expectedSafeFactGroups")).isNotEmpty();
			assertThat(item.path("forbiddenOutputTerms")).isNotEmpty();
		}
		return dataset;
	}

	static String documentId(JsonNode document) {
		return document.has("documentId") ? document.path("documentId").asText()
				: document.path("id").asText();
	}

	static String filename(JsonNode document) {
		return document.has("fileName") ? document.path("fileName").asText()
				: document.path("filename").asText();
	}

	static String text(JsonNode document) {
		return document.has("content") ? document.path("content").asText()
				: document.path("text").asText();
	}

	private byte[] resourceBytes(String resource) throws Exception {
		try (InputStream input = getClass().getResourceAsStream(resource)) {
			assertThat(input).isNotNull();
			return input.readAllBytes();
		}
	}

	private static List<String> strings(JsonNode array) {
		List<String> values = new ArrayList<>();
		for (JsonNode item : array) {
			values.add(item.isString() ? item.asText() : item.toString());
		}
		return values;
	}

	private static String normalize(String value) {
		return value.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
	}

	static String sha256(byte[] value) throws Exception {
		return HexFormat.of().formatHex(
				MessageDigest.getInstance("SHA-256").digest(value));
	}
}
