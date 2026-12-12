package dev.ragent.next.knowledge;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("app.knowledge.embedding")
public record KnowledgeEmbeddingProperties(String mode, String baseUrl, String model,
		String modelDigest, int dimension, Duration timeout, int batchSize) {

	public KnowledgeEmbeddingProperties {
		mode = mode == null ? "fake" : mode.strip().toLowerCase(Locale.ROOT);
		if (!mode.equals("fake") && !mode.equals("ollama")) {
			throw new IllegalArgumentException("Knowledge embedding mode must be fake or ollama");
		}
		if (model == null || model.isBlank() || model.length() > 128) {
			throw new IllegalArgumentException("Knowledge embedding model must be bounded");
		}
		if (dimension != 1024) {
			throw new IllegalArgumentException("Knowledge embedding dimension must be 1024");
		}
		timeout = timeout == null ? Duration.ofSeconds(30) : timeout;
		if (timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofSeconds(30)) > 0) {
			throw new IllegalArgumentException("Knowledge embedding timeout is invalid");
		}
		if (batchSize < 1 || batchSize > 4) {
			throw new IllegalArgumentException("Knowledge embedding batch size must be between 1 and 4");
		}
		if (mode.equals("ollama")) {
			URI uri = URI.create(baseUrl == null ? "" : baseUrl.strip());
			if (!"http".equals(uri.getScheme()) || uri.getHost() == null
					|| uri.getUserInfo() != null || uri.getQuery() != null
					|| uri.getFragment() != null || !uri.getPath().isEmpty()) {
				throw new IllegalArgumentException("Knowledge Ollama endpoint must be a fixed internal HTTP root");
			}
			if (modelDigest == null || modelDigest.isBlank() || modelDigest.length() > 128) {
				throw new IllegalArgumentException("Knowledge Ollama model digest is required");
			}
		}
	}
}
