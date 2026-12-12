package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.annotation.DirtiesContext;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import(KnowledgeIngestionDeletionRaceTests.BlockingConfiguration.class)
class KnowledgeIngestionDeletionRaceTests extends KnowledgeIntegrationTest {

	@Test
	void lateActivationCannotResurrectADeletedDocument() throws Exception {
		BlockingConfiguration.entered = new CountDownLatch(1);
		BlockingConfiguration.release = new CountDownLatch(1);
		UUID accountId = createAccount("knowledge-delete-ingestion");
		UUID knowledgeBaseId = knowledge.create(accountId, "Delete ingestion race").id();
		DocumentView uploaded = knowledge.upload(accountId, knowledgeBaseId, "race.txt",
				"Synthetic deletion race".getBytes(StandardCharsets.UTF_8));
		assertThat(BlockingConfiguration.entered.await(5, TimeUnit.SECONDS)).isTrue();

		knowledge.deleteDocument(accountId, knowledgeBaseId, uploaded.id());
		BlockingConfiguration.release.countDown();
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (ingestion.hasRunningIngestion() && System.nanoTime() < deadline) {
			Thread.sleep(25);
		}
		assertThat(ingestion.hasRunningIngestion()).isFalse();
		assertThat(jdbc.sql("select count(*) from knowledge_document where id = :id")
			.param("id", uploaded.id())
			.query(Long.class)
			.single()).isZero();
		assertThat(jdbc.sql("select count(*) from knowledge_document_version")
			.query(Long.class)
			.single()).isZero();
		assertThat(jdbc.sql("select count(*) from knowledge_chunk")
			.query(Long.class)
			.single()).isZero();
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class BlockingConfiguration {

		static volatile CountDownLatch entered;
		static volatile CountDownLatch release;

		@Bean
		@Primary
		KnowledgeEmbeddingClient blockingKnowledgeEmbeddingClient() {
			return new KnowledgeEmbeddingClient() {
				private final Identity identity = new Identity("test", "blocking", "v1",
						1024, "test");

				@Override
				public EmbeddingResult embed(List<String> inputs) {
					entered.countDown();
					try {
						release.await();
					}
					catch (InterruptedException exception) {
						Thread.currentThread().interrupt();
					}
					return new EmbeddingResult(List.of(new float[1024]), identity);
				}

				@Override
				public Identity identity() {
					return identity;
				}
			};
		}
	}
}
