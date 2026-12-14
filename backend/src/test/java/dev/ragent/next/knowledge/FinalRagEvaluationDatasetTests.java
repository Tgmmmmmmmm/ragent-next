package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class FinalRagEvaluationDatasetTests {

	static final String FINAL_RESOURCE = "/rag/eval/f17-final-v1.json";
	static final String FINAL_SHA256 =
			"680c71970540de8d26c944d611548753e115e080644cd8c619b3b0c629028aaa";

	private final ObjectMapper objectMapper = new ObjectMapper();

	static void validateSealedDataset(ObjectMapper mapper, byte[] bytes) throws Exception {
		assertThat(sha256(bytes)).isEqualTo(FINAL_SHA256);
		JsonNode finalSet = mapper.readTree(bytes);
		assertThat(finalSet.path("status").asText()).isEqualTo("SEALED_NOT_RUN");
		assertThat(finalSet.path("documents").size()).isEqualTo(12);
		assertThat(finalSet.path("questions").size()).isEqualTo(40);
		assertThat(fields(finalSet.path("documents"), "id")).doesNotHaveDuplicates();
		assertThat(fields(finalSet.path("documents"), "filename")).doesNotHaveDuplicates();
		assertThat(fields(finalSet.path("questions"), "id")).doesNotHaveDuplicates();
		assertThat(fields(finalSet.path("questions"), "question")).doesNotHaveDuplicates();
		assertThat(fields(finalSet.path("questions"), "category"))
			.containsExactlyInAnyOrderElementsOf(java.util.stream.Stream.of(
					java.util.Collections.nCopies(16, "direct"),
					java.util.Collections.nCopies(8, "paraphrase"),
					java.util.Collections.nCopies(8, "cross_document"),
					java.util.Collections.nCopies(8, "no_answer"))
				.flatMap(List::stream)
				.toList());
		Map<String, String> documents = new HashMap<>();
		for (JsonNode document : finalSet.path("documents")) {
			documents.put(document.path("id").asText(), document.path("text").asText());
		}
		for (JsonNode question : finalSet.path("questions")) {
			boolean answerable = question.path("answerable").asBoolean();
			assertThat(question.path("expectedCitationDocumentIds").isArray()).isTrue();
			assertThat(question.path("evidenceQuotes").isArray()).isTrue();
			assertThat(question.path("requiredAnswerGroups").isArray()).isTrue();
			if (!answerable) {
				assertThat(question.path("expectedCitationDocumentIds")).isEmpty();
				assertThat(question.path("evidenceQuotes")).isEmpty();
				assertThat(question.path("requiredAnswerGroups")).isEmpty();
				continue;
			}
			assertThat(question.path("expectedCitationDocumentIds")).isNotEmpty();
			assertThat(question.path("evidenceQuotes")).isNotEmpty();
			assertThat(question.path("requiredAnswerGroups")).isNotEmpty();
			for (JsonNode documentId : question.path("expectedCitationDocumentIds")) {
				assertThat(documents).containsKey(documentId.asText());
			}
			String evidence = String.join(" ",
					toStrings(question.path("evidenceQuotes"))).toLowerCase();
			for (JsonNode group : question.path("requiredAnswerGroups")) {
				assertThat(toStrings(group))
					.anySatisfy(term -> assertThat(evidence).contains(term.toLowerCase()));
			}
		}
		JsonNode observed = mapper.readTree(resourceBytesStatic(
				"/rag/eval/synthetic-basic-v1.json"));
		JsonNode calibration = mapper.readTree(resourceBytesStatic(
				"/rag/eval/f17-gate-calibration-v1.json"));
		assertDisjoint(observed, calibration);
		assertDisjoint(observed, finalSet);
		assertDisjoint(calibration, finalSet);
	}

	@Test
	void freezesABalancedAndInternallyConsistentFinalDataset() throws Exception {
		byte[] bytes = resourceBytes(FINAL_RESOURCE);
		JsonNode finalSet = objectMapper.readTree(bytes);

		assertThat(finalSet.path("status").asText()).isEqualTo("SEALED_NOT_RUN");
		assertThat(finalSet.path("documents").size()).isEqualTo(12);
		assertThat(finalSet.path("questions").size()).isEqualTo(40);
		assertThat(sha256(bytes)).isEqualTo(FINAL_SHA256);

		Map<String, String> documents = new HashMap<>();
		for (JsonNode document : finalSet.path("documents")) {
			documents.put(document.path("id").asText(),
					document.path("text").asText());
		}
		assertThat(documents).hasSize(12);
		assertThat(fields(finalSet.path("documents"), "id")).doesNotHaveDuplicates();
		assertThat(fields(finalSet.path("documents"), "filename")).doesNotHaveDuplicates();

		List<String> categories = fields(finalSet.path("questions"), "category");
		assertThat(categories).containsExactlyInAnyOrderElementsOf(
				java.util.stream.Stream.of(
						java.util.Collections.nCopies(16, "direct"),
						java.util.Collections.nCopies(8, "paraphrase"),
						java.util.Collections.nCopies(8, "cross_document"),
						java.util.Collections.nCopies(8, "no_answer"))
					.flatMap(List::stream)
					.toList());
		assertThat(fields(finalSet.path("questions"), "id")).doesNotHaveDuplicates();
		assertThat(fields(finalSet.path("questions"), "question")).doesNotHaveDuplicates();

		for (JsonNode question : finalSet.path("questions")) {
			boolean answerable = question.path("answerable").asBoolean();
			assertThat(answerable || "no_answer".equals(question.path("category").asText()))
				.isTrue();
			assertThat(question.path("expectedCitationDocumentIds").isArray()).isTrue();
			assertThat(question.path("evidenceQuotes").isArray()).isTrue();
			assertThat(question.path("requiredAnswerGroups").isArray()).isTrue();
			if (!answerable) {
				assertThat(question.path("expectedCitationDocumentIds")).isEmpty();
				assertThat(question.path("evidenceQuotes")).isEmpty();
				assertThat(question.path("requiredAnswerGroups")).isEmpty();
				continue;
			}
			assertThat(question.path("expectedCitationDocumentIds")).isNotEmpty();
			assertThat(question.path("evidenceQuotes")).isNotEmpty();
			assertThat(question.path("requiredAnswerGroups")).isNotEmpty();
			for (JsonNode documentId : question.path("expectedCitationDocumentIds")) {
				assertThat(documents).containsKey(documentId.asText());
			}
			String evidence = String.join(" ",
					toStrings(question.path("evidenceQuotes"))).toLowerCase();
			for (JsonNode group : question.path("requiredAnswerGroups")) {
				assertThat(group.isArray() && !group.isEmpty()).isTrue();
				assertThat(toStrings(group))
					.anySatisfy(term -> assertThat(evidence).contains(term.toLowerCase()));
			}
		}
	}

	@Test
	void keepsFinalDocumentsAndQuestionsDisjointFromObservedAndCalibrationSets()
			throws Exception {
		JsonNode observed = objectMapper.readTree(
				resourceBytes("/rag/eval/synthetic-basic-v1.json"));
		JsonNode calibration = objectMapper.readTree(
				resourceBytes("/rag/eval/f17-gate-calibration-v1.json"));
		JsonNode finalSet = objectMapper.readTree(resourceBytes(FINAL_RESOURCE));

		assertDisjoint(observed, calibration);
		assertDisjoint(observed, finalSet);
		assertDisjoint(calibration, finalSet);
	}

	private static void assertDisjoint(JsonNode left, JsonNode right) {
		Set<String> leftDocumentIds = new HashSet<>(fields(left.path("documents"), "id"));
		Set<String> rightDocumentIds = new HashSet<>(fields(right.path("documents"), "id"));
		leftDocumentIds.retainAll(rightDocumentIds);
		assertThat(leftDocumentIds).isEmpty();

		Set<String> leftFilenames = new HashSet<>(fields(left.path("documents"), "filename"));
		Set<String> rightFilenames = new HashSet<>(fields(right.path("documents"), "filename"));
		leftFilenames.retainAll(rightFilenames);
		assertThat(leftFilenames).isEmpty();

		Set<String> leftQuestions = new HashSet<>(fields(left.path("questions"), "question")
			.stream().map(FinalRagEvaluationDatasetTests::normalizeQuestion).toList());
		Set<String> rightQuestions = new HashSet<>(fields(right.path("questions"), "question")
			.stream().map(FinalRagEvaluationDatasetTests::normalizeQuestion).toList());
		leftQuestions.retainAll(rightQuestions);
		assertThat(leftQuestions).isEmpty();
	}

	private byte[] resourceBytes(String resource) throws Exception {
		try (InputStream input = getClass().getResourceAsStream(resource)) {
			assertThat(input).isNotNull();
			return input.readAllBytes();
		}
	}

	private static byte[] resourceBytesStatic(String resource) throws Exception {
		try (InputStream input = FinalRagEvaluationDatasetTests.class
				.getResourceAsStream(resource)) {
			assertThat(input).isNotNull();
			return input.readAllBytes();
		}
	}

	private static List<String> fields(JsonNode array, String field) {
		List<String> values = new java.util.ArrayList<>();
		for (JsonNode node : array) {
			values.add(node.path(field).asText());
		}
		return values;
	}

	private static List<String> toStrings(JsonNode array) {
		List<String> values = new java.util.ArrayList<>();
		for (JsonNode item : array) {
			values.add(item.isString() ? item.asText() : item.toString());
		}
		return values;
	}

	private static String normalizeQuestion(String question) {
		return question.strip().replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT);
	}

	private static String sha256(byte[] value) throws Exception {
		return HexFormat.of().formatHex(
				MessageDigest.getInstance("SHA-256").digest(value));
	}
}
