package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.annotation.DirtiesContext;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import(KnowledgeIngestionShutdownTests.BlockingConfiguration.class)
class KnowledgeIngestionShutdownTests extends KnowledgeIntegrationTest {

	@Test
	void shutdownReleasesRunningAndQueuedReservations() throws Exception {
		BlockingConfiguration.entered = new CountDownLatch(1);
		BlockingConfiguration.release = new CountDownLatch(1);
		UUID accountId = createAccount("knowledge-shutdown-capacity");
		UUID knowledgeBaseId = knowledge.create(accountId, "Shutdown capacity").id();
		for (int index = 0; index < 4; index++) {
			knowledge.upload(accountId, knowledgeBaseId, "shutdown-" + index + ".txt",
					"Synthetic shutdown".getBytes(StandardCharsets.UTF_8));
		}
		assertThat(BlockingConfiguration.entered.await(5, TimeUnit.SECONDS)).isTrue();

		AtomicBoolean drained = new AtomicBoolean();
		Thread shutdown = Thread.startVirtualThread(() -> drained.set(ingestion.shutdownAndAwait(
				System.nanoTime() + TimeUnit.SECONDS.toNanos(3))));
		Thread.sleep(100);
		BlockingConfiguration.release.countDown();
		shutdown.join(5_000);

		assertThat(shutdown.isAlive()).isFalse();
		assertThat(drained).isTrue();
		assertThat(ingestion.hasRunningIngestion()).isFalse();
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class BlockingConfiguration {

		static volatile CountDownLatch entered;
		static volatile CountDownLatch release;

		@Bean
		@Primary
		KnowledgeEmbeddingClient blockingKnowledgeEmbeddingClient() {
			return new KnowledgeEmbeddingClient() {
				private final Identity identity = new Identity("test", "shutdown", "v1",
						1024, "test");

				@Override
				public EmbeddingResult embed(List<String> inputs) {
					entered.countDown();
					boolean released = false;
					while (!released) {
						try {
							release.await();
							released = true;
						}
						catch (InterruptedException exception) {
							Thread.interrupted();
						}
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
