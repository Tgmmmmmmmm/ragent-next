package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class KnowledgeCapacityReservationTests extends KnowledgeIntegrationTest {

	@Test
	void capacityRejectionPrecedesDurableUploadAndReplaceState() throws Exception {
		UUID accountId = createAccount("knowledge-capacity-reservation");
		UUID knowledgeBaseId = knowledge.create(accountId, "Capacity reservation").id();
		DocumentView original = knowledge.upload(accountId, knowledgeBaseId, "original.txt",
				"Synthetic original".getBytes(StandardCharsets.UTF_8));
		awaitReady(accountId, knowledgeBaseId, original.id());

		List<KnowledgeIngestionService.Reservation> reservations = new ArrayList<>();
		try {
			for (int index = 0; index < 9; index++) {
				KnowledgeIngestionService.Reservation reservation = ingestion.reserve();
				assertThat(reservation).isNotNull();
				reservations.add(reservation);
			}
			assertThat(ingestion.reserve()).isNull();

			assertThatThrownBy(() -> knowledge.replace(accountId, knowledgeBaseId, original.id(),
					"rejected.txt", "Synthetic rejection".getBytes(StandardCharsets.UTF_8)))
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
		}
		finally {
			reservations.forEach(KnowledgeIngestionService.Reservation::close);
		}

		DocumentView accepted = knowledge.replace(accountId, knowledgeBaseId, original.id(),
				"accepted.txt", "Synthetic accepted".getBytes(StandardCharsets.UTF_8));
		assertThat(accepted.filename()).isEqualTo("accepted.txt");
		DocumentView ready = awaitReady(accountId, knowledgeBaseId, original.id());
		assertThat(ready.filename()).isEqualTo("accepted.txt");
		assertThat(ready.versionNumber()).isEqualTo(2);
	}

	private DocumentView awaitReady(UUID accountId, UUID knowledgeBaseId, UUID documentId)
			throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (System.nanoTime() < deadline) {
			DocumentView document = knowledge.document(accountId, knowledgeBaseId, documentId);
			if ("READY".equals(document.status())
					&& "READY".equals(document.versionStatus())) {
				return document;
			}
			Thread.sleep(25);
		}
		throw new AssertionError("Knowledge document did not become READY");
	}
}
