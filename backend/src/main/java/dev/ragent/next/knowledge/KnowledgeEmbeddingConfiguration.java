package dev.ragent.next.knowledge;

import java.time.Clock;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
class KnowledgeEmbeddingConfiguration {

	@Bean
	KnowledgeEmbeddingClient knowledgeEmbeddingClient(KnowledgeEmbeddingProperties properties,
			ObjectMapper objectMapper, Clock clock) {
		KnowledgeEmbeddingClient delegate = switch (properties.mode()) {
			case "fake" -> new HashKnowledgeEmbeddingClient(properties.dimension());
			case "ollama" -> new OllamaKnowledgeEmbeddingClient(properties, objectMapper);
			default -> throw new IllegalStateException("Unsupported knowledge embedding mode");
		};
		return new KnowledgeInferenceGate(delegate, clock, properties.timeout());
	}
}
