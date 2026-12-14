package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;

class KnowledgeSearchServiceTimeoutTests {

	@Test
	void boundsExplicitSearchDeadlineToTheEmbeddingTimeout() {
		Duration embeddingTimeout = Duration.ofSeconds(30);

		assertThat(KnowledgeSearchService.boundedQueryTimeout(null, embeddingTimeout)).isNull();
		assertThat(KnowledgeSearchService.boundedQueryTimeout(Duration.ofSeconds(10),
				embeddingTimeout)).isEqualTo(Duration.ofSeconds(10));
		assertThat(KnowledgeSearchService.boundedQueryTimeout(Duration.ofSeconds(120),
				embeddingTimeout)).isEqualTo(Duration.ofSeconds(30));
	}
}
