package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

class HashKnowledgeEmbeddingClientTests {

	@Test
	void producesDeterministicFiniteBoundedVectors() {
		HashKnowledgeEmbeddingClient client = new HashKnowledgeEmbeddingClient(1024);

		KnowledgeEmbeddingClient.EmbeddingResult first = client.embed(
				List.of("Synthetic refund policy", "合成退款政策"));
		KnowledgeEmbeddingClient.EmbeddingResult second = client.embed(
				List.of("Synthetic refund policy", "合成退款政策"));

		assertThat(first.vectors()).hasSize(2);
		assertThat(first.vectors()).allSatisfy(vector -> {
			assertThat(vector).hasSize(1024);
			double norm = 0;
			for (float value : vector) {
				assertThat(Float.isFinite(value)).isTrue();
				norm += value * value;
			}
			assertThat(norm).isBetween(0.999999, 1.000001);
		});
		assertThat(first.vectors().getFirst()).containsExactly(second.vectors().getFirst());
		assertThat(first.vectors().get(1)).containsExactly(second.vectors().get(1));
	}
}
