package dev.ragent.next.knowledge;

import java.time.Instant;
import java.util.List;

interface KnowledgeEmbeddingClient {

	EmbeddingResult embed(List<String> inputs);

	default EmbeddingResult embed(List<String> inputs, Instant deadline) {
		return embed(inputs);
	}

	Identity identity();

	record Identity(String provider, String model, String digest, int dimension,
			String inputStrategy) {
	}

	record EmbeddingResult(List<float[]> vectors, Identity identity) {
	}
}
