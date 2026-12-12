package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.annotation.DirtiesContext;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import(KnowledgeSearchDisableRaceTests.BlockingConfiguration.class)
class KnowledgeSearchDisableRaceTests extends KnowledgeIntegrationTest {

	@Autowired
	private KnowledgeSearchService search;

	@Test
	void disableDuringQueryEmbeddingRejectsEvidenceAfterCompletion() throws Exception {
		BlockingConfiguration.entered = new CountDownLatch(1);
		BlockingConfiguration.release = new CountDownLatch(1);
		UUID accountId = createAccount("knowledge-disable-search");
		UUID knowledgeBaseId = knowledge.create(accountId, "Disable search race").id();
		insertReadyDocument(accountId, knowledgeBaseId);
		AtomicReference<Throwable> outcome = new AtomicReference<>();
		Thread query = Thread.startVirtualThread(() -> {
			try {
				search.search(accountId, knowledgeBaseId,
						new KnowledgeSearchRequest("synthetic", 5));
			}
			catch (Throwable exception) {
				outcome.set(exception);
			}
		});
		assertThat(BlockingConfiguration.entered.await(5, TimeUnit.SECONDS)).isTrue();
		jdbc.sql("update account set enabled = false where id = :id")
			.param("id", accountId)
			.update();
		BlockingConfiguration.release.countDown();
		query.join(5_000);

		assertThat(query.isAlive()).isFalse();
		assertThat(outcome.get())
			.isInstanceOf(KnowledgeApiException.class)
			.extracting(exception -> ((KnowledgeApiException) exception).code())
			.isEqualTo("knowledge_not_found");
	}

	private void insertReadyDocument(UUID accountId, UUID knowledgeBaseId) {
		UUID documentId = UUID.randomUUID();
		UUID versionId = UUID.randomUUID();
		Timestamp now = Timestamp.from(Instant.now());
		byte[] content = "synthetic".getBytes(StandardCharsets.UTF_8);
		jdbc.sql("""
				insert into knowledge_document
					(id, knowledge_base_id, account_id, filename, status,
						active_version_id, created_at, updated_at)
				values (:id, :knowledgeBaseId, :accountId, 'race.txt', 'UPLOADED',
					null, :now, :now)
				""")
			.param("id", documentId)
			.param("knowledgeBaseId", knowledgeBaseId)
			.param("accountId", accountId)
			.param("now", now)
			.update();
		jdbc.sql("""
				insert into knowledge_document_version
					(id, document_id, version_number, content_type, byte_size,
						content_sha256, content_bytes, content_text, status,
						embedding_provider, embedding_model, embedding_model_digest,
						embedding_dimension, embedding_input_strategy, chunk_count,
						created_at, updated_at)
				values (:id, :documentId, 1, 'text/plain', :byteSize,
					repeat('d', 64), :bytes, 'synthetic', 'READY',
					'test', 'blocking', 'v1', 1024, 'test', 1, :now, :now)
				""")
			.param("id", versionId)
			.param("documentId", documentId)
			.param("byteSize", content.length)
			.param("bytes", content)
			.param("now", now)
			.update();
		jdbc.sql("""
				update knowledge_document
				set active_version_id = :versionId, status = 'READY'
				where id = :documentId
				""")
			.param("versionId", versionId)
			.param("documentId", documentId)
			.update();
		jdbc.sql("""
				insert into knowledge_chunk
					(id, version_id, chunk_index, content_text, start_offset, end_offset,
						embedding, created_at)
				values (:id, :versionId, 0, 'synthetic', 0, 9,
					cast(:embedding as vector), :now)
				""")
			.param("id", UUID.randomUUID())
			.param("versionId", versionId)
			.param("embedding", "[" + "1" + ",0".repeat(1023) + "]")
			.param("now", now)
			.update();
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class BlockingConfiguration {

		static volatile CountDownLatch entered;
		static volatile CountDownLatch release;

		@Bean
		@Primary
		KnowledgeEmbeddingClient blockingSearchEmbeddingClient() {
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
					float[] vector = new float[1024];
					vector[0] = 1;
					return new EmbeddingResult(List.of(vector), identity);
				}

				@Override
				public Identity identity() {
					return identity;
				}
			};
		}
	}
}
