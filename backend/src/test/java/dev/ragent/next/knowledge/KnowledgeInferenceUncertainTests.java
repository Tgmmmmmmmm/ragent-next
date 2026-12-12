package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.annotation.DirtiesContext;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import(KnowledgeInferenceUncertainTests.UncertainConfiguration.class)
class KnowledgeInferenceUncertainTests extends KnowledgeIntegrationTest {

	@Autowired
	private KnowledgeSearchService search;

	@Test
	void uncertainTransportKeepsCandidateProcessingAndClosesInference() throws Exception {
		UUID accountId = createAccount("knowledge-uncertain");
		UUID knowledgeBaseId = knowledge.create(accountId, "Uncertain library").id();
		DocumentView uploaded = knowledge.upload(accountId, knowledgeBaseId, "uncertain.txt",
				"Synthetic uncertain transport".getBytes(StandardCharsets.UTF_8));

		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (ingestion.hasRunningIngestion() && System.nanoTime() < deadline) {
			Thread.sleep(25);
		}
		DocumentView processing = knowledge.document(accountId, knowledgeBaseId, uploaded.id());
		assertThat(processing.status()).isEqualTo("PROCESSING");
		assertThat(processing.versionStatus()).isEqualTo("PROCESSING");
		assertThat(processing.activeVersionId()).isNull();
		assertThatThrownBy(() -> search.search(accountId, knowledgeBaseId,
				new KnowledgeSearchRequest("uncertain", 5)))
			.isInstanceOf(KnowledgeApiException.class)
			.extracting(exception -> ((KnowledgeApiException) exception).code())
			.isEqualTo("inference_unavailable");
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class UncertainConfiguration {

		@Bean
		@Primary
		KnowledgeEmbeddingClient uncertainKnowledgeEmbeddingClient() {
			KnowledgeEmbeddingClient delegate = new KnowledgeEmbeddingClient() {
				private final Identity identity = new Identity("test", "uncertain", "v1",
						1024, "test");

				@Override
				public EmbeddingResult embed(List<String> inputs) {
					throw new OllamaInferenceUncertainException("Synthetic timeout",
							new SocketTimeoutException("synthetic"));
				}

				@Override
				public Identity identity() {
					return identity;
				}
			};
			return new KnowledgeInferenceGate(delegate, Clock.systemUTC(),
					Duration.ofMillis(100));
		}
	}
}
