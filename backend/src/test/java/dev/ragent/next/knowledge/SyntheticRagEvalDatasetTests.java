package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.HashSet;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class SyntheticRagEvalDatasetTests {

	@Test
	void fixedDatasetStartsWithTenDocumentsAndFortyQuestions() throws Exception {
		try (InputStream input = getClass().getResourceAsStream(
				"/rag/eval/synthetic-basic-v1.json")) {
			assertThat(input).isNotNull();
			var root = new ObjectMapper().readTree(input);
			assertThat(root.path("documents").size()).isEqualTo(10);
			assertThat(root.path("questions").size()).isEqualTo(40);
			assertThat(values(root.path("questions"), "id"))
				.hasSize(40)
				.doesNotHaveDuplicates();
			assertThat(values(root.path("documents"), "id"))
				.hasSize(10)
				.doesNotHaveDuplicates();
			var documentIds = new HashSet<>(values(root.path("documents"), "id"));
			assertThat(values(root.path("questions"), "category"))
				.containsExactlyInAnyOrderElementsOf(java.util.stream.Stream.concat(
						java.util.stream.Stream.concat(
								java.util.Collections.nCopies(16, "direct").stream(),
								java.util.Collections.nCopies(8, "paraphrase").stream()),
						java.util.stream.Stream.concat(
								java.util.Collections.nCopies(8, "cross_section").stream(),
								java.util.Collections.nCopies(8, "no_answer").stream()))
					.toList());
			for (tools.jackson.databind.JsonNode question : root.path("questions")) {
				if (question.path("answerable").asBoolean()) {
					assertThat(documentIds.contains(question.path("expectedDocumentId").asText()))
						.isTrue();
				}
				else {
					assertThat(question.path("category").asText()).isEqualTo("no_answer");
					assertThat(question.path("expectedDocumentId").isNull()).isTrue();
				}
			}
		}
	}

	private static java.util.List<String> values(tools.jackson.databind.JsonNode array,
			String field) {
		java.util.List<String> result = new java.util.ArrayList<>();
		for (tools.jackson.databind.JsonNode node : array) {
			result.add(node.path(field).asText());
		}
		return result;
	}
}
