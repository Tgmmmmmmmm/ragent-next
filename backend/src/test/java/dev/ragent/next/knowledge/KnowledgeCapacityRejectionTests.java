package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class KnowledgeCapacityRejectionTests extends KnowledgeIntegrationTest {

	@Test
	void rejectedSchedulingLeavesNoMisleadingStateOrQuotaUse() throws Exception {
		UUID accountId = createAccount("knowledge-capacity");
		UUID knowledgeBaseId = knowledge.create(accountId, "Capacity library").id();
		DocumentView original = knowledge.upload(accountId, knowledgeBaseId, "original.txt",
				"Synthetic original".getBytes(StandardCharsets.UTF_8));
		awaitReady(accountId, knowledgeBaseId, original.id());
		assertThat(ingestion.shutdownAndAwait(System.nanoTime()
				+ java.util.concurrent.TimeUnit.SECONDS.toNanos(2))).isTrue();

		assertThatThrownBy(() -> knowledge.replace(accountId, knowledgeBaseId, original.id(),
				"rejected.txt", "Synthetic replacement".getBytes(StandardCharsets.UTF_8)))
			.isInstanceOf(KnowledgeApiException.class)
			.extracting(exception -> ((KnowledgeApiException) exception).code())
			.isEqualTo("ingestion_busy");
		assertThatThrownBy(() -> knowledge.upload(accountId, knowledgeBaseId, "busy.txt",
				"Synthetic busy".getBytes(StandardCharsets.UTF_8)))
			.isInstanceOf(KnowledgeApiException.class)
			.extracting(exception -> ((KnowledgeApiException) exception).code())
			.isEqualTo("ingestion_busy");

		DocumentView unchanged = knowledge.document(accountId, knowledgeBaseId, original.id());
		assertThat(unchanged.filename()).isEqualTo("original.txt");
		assertThat(unchanged.status()).isEqualTo("READY");
		assertThat(unchanged.versionNumber()).isEqualTo(1);
		assertThat(jdbc.sql("select count(*) from knowledge_document where account_id = :accountId")
			.param("accountId", accountId)
			.query(Long.class)
			.single()).isEqualTo(1L);
		assertThat(jdbc.sql("""
				select count(*) from knowledge_document_version v
				join knowledge_document d on d.id = v.document_id
				where d.account_id = :accountId
				""")
			.param("accountId", accountId)
			.query(Long.class)
			.single()).isEqualTo(1L);
		assertThat(jdbc.sql("""
				select coalesce(sum(v.byte_size), 0) from knowledge_document_version v
				join knowledge_document d on d.id = v.document_id
				where d.account_id = :accountId
				""")
			.param("accountId", accountId)
			.query(Long.class)
			.single()).isEqualTo((long) "Synthetic original".getBytes(StandardCharsets.UTF_8).length);
	}

	private void awaitReady(UUID accountId, UUID knowledgeBaseId, UUID documentId)
			throws InterruptedException {
		long deadline = System.nanoTime()
				+ java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
		while (System.nanoTime() < deadline) {
			DocumentView document = knowledge.document(accountId, knowledgeBaseId, documentId);
			if ("READY".equals(document.status())) {
				return;
			}
			Thread.sleep(25);
		}
		throw new AssertionError("Knowledge document did not become READY");
	}
}
