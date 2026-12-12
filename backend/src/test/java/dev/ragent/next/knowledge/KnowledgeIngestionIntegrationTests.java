package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class KnowledgeIngestionIntegrationTests extends KnowledgeIntegrationTest {

	@Autowired
	private KnowledgeSearchService search;

	@Test
	void ingestsChunksAndRetrievesOnlyOwnedActiveVersion() throws Exception {
		UUID accountId = createAccount("knowledge-ingest");
		UUID otherAccountId = createAccount("knowledge-search-other");
		UUID knowledgeBaseId = knowledge.create(accountId, "Retrieval library").id();
		DocumentView uploaded = knowledge.upload(accountId, knowledgeBaseId, "manual.txt",
				("Synthetic handbook\n\n"
						+ "Refund policy: synthetic orders can be returned within thirty days.\n\n"
						+ "Shipping policy: synthetic tracking appears after dispatch.")
					.getBytes(StandardCharsets.UTF_8));

		DocumentView ready = awaitDocument(accountId, knowledgeBaseId, uploaded.id(), "READY");

		assertThat(ready.activeVersionId()).isNotNull();
		assertThat(ready.versionStatus()).isEqualTo("READY");
		assertThat(ready.failureCode()).isNull();
		assertThat(jdbc.sql("""
				select count(*) from knowledge_chunk where version_id = :versionId
				""")
			.param("versionId", ready.activeVersionId())
			.query(Long.class)
			.single()).isPositive();
		assertThat(jdbc.sql("""
				select vector_dims(embedding) from knowledge_chunk
				where version_id = :versionId order by chunk_index limit 1
				""")
			.param("versionId", ready.activeVersionId())
			.query(Integer.class)
			.single()).isEqualTo(1024);
		assertThat(jdbc.sql("""
				select embedding_model from knowledge_document_version where id = :versionId
				""")
			.param("versionId", ready.activeVersionId())
			.query(String.class)
			.single()).isEqualTo("synthetic-hash-embedding");

		var hits = search.search(accountId, knowledgeBaseId,
				new KnowledgeSearchRequest("synthetic refund within thirty days", 5));

		assertThat(hits).isNotEmpty();
		assertThat(hits.getFirst().documentId()).isEqualTo(uploaded.id());
		assertThat(hits.getFirst().versionId()).isEqualTo(ready.activeVersionId());
		assertThat(hits.getFirst().text()).contains("Refund policy");
		assertThat(hits.getFirst().startOffset()).isGreaterThanOrEqualTo(0);
		assertThat(hits.getFirst().endOffset()).isGreaterThan(hits.getFirst().startOffset());
		jdbc.sql("""
				update knowledge_document_version
				set embedding_model = 'different-synthetic-model'
				where id = :versionId
				""")
			.param("versionId", ready.activeVersionId())
			.update();
		assertThat(search.search(accountId, knowledgeBaseId,
				new KnowledgeSearchRequest("synthetic refund within thirty days", 5))).isEmpty();
		assertThatThrownBy(() -> search.search(otherAccountId, knowledgeBaseId,
				new KnowledgeSearchRequest("refund", 5)))
			.isInstanceOf(KnowledgeApiException.class)
			.extracting(exception -> ((KnowledgeApiException) exception).code())
			.isEqualTo("knowledge_not_found");
	}

	@Test
	void failedReplacementKeepsActiveVersionAndRetryActivatesNewVersion() throws Exception {
		UUID accountId = createAccount("knowledge-replace");
		UUID knowledgeBaseId = knowledge.create(accountId, "Replacement library").id();
		DocumentView uploaded = knowledge.upload(accountId, knowledgeBaseId, "manual.txt",
				"Old synthetic refund policy.".getBytes(StandardCharsets.UTF_8));
		DocumentView first = awaitDocument(accountId, knowledgeBaseId, uploaded.id(), "READY");
		UUID firstVersionId = first.activeVersionId();

		jdbc.sql("""
				create function reject_synthetic_chunk() returns trigger language plpgsql as $$
				begin
				    raise exception 'synthetic chunk rejection';
				end;
				$$
				""").update();
		jdbc.sql("""
				create trigger reject_synthetic_chunk before insert on knowledge_chunk
				for each row execute function reject_synthetic_chunk()
				""").update();
		try {
			knowledge.replace(accountId, knowledgeBaseId, uploaded.id(), "manual-v2.txt",
					"New synthetic shipping policy.".getBytes(StandardCharsets.UTF_8));
			DocumentView failed = awaitVersionStatus(accountId, knowledgeBaseId, uploaded.id(),
					"FAILED");
			assertThat(failed.activeVersionId()).isEqualTo(firstVersionId);
			assertThat(failed.filename()).isEqualTo("manual-v2.txt");
			assertThat(failed.versionNumber()).isEqualTo(2);
			assertThat(failed.versionStatus()).isEqualTo("FAILED");
			assertThat(failed.failureCode()).isEqualTo("ingestion_failed");
			assertThat(jdbc.sql("""
					select count(*) from knowledge_chunk where version_id = :versionId
					""")
				.param("versionId", firstVersionId)
				.query(Long.class)
				.single()).isPositive();
			assertThat(knowledge.source(accountId, knowledgeBaseId, uploaded.id()).bytes())
				.isEqualTo("Old synthetic refund policy.".getBytes(StandardCharsets.UTF_8));
		}
		finally {
			jdbc.sql("drop trigger reject_synthetic_chunk on knowledge_chunk").update();
			jdbc.sql("drop function reject_synthetic_chunk()").update();
		}

		knowledge.retryIngestion(accountId, knowledgeBaseId, uploaded.id());
		DocumentView retried = awaitReadyVersion(accountId, knowledgeBaseId, uploaded.id(), 2);

		assertThat(retried.activeVersionId()).isNotEqualTo(firstVersionId);
		assertThat(retried.versionNumber()).isEqualTo(2);
		assertThat(retried.versionStatus()).isEqualTo("READY");
		assertThat(jdbc.sql("""
				select count(*) from knowledge_chunk where version_id = :versionId
				""")
			.param("versionId", firstVersionId)
			.query(Long.class)
			.single()).isPositive();
	}

	@Test
	void rejectsReplacementWhileTheLatestCandidateIsAlreadyInProgress() throws Exception {
		UUID accountId = createAccount("knowledge-candidate");
		UUID knowledgeBaseId = knowledge.create(accountId, "Candidate library").id();
		DocumentView uploaded = knowledge.upload(accountId, knowledgeBaseId, "manual.txt",
				"Active synthetic policy.".getBytes(StandardCharsets.UTF_8));
		DocumentView ready = awaitDocument(accountId, knowledgeBaseId, uploaded.id(), "READY");
		insertVersion(uploaded.id(), 2, "PROCESSING", null, "Second synthetic policy.");

		assertThatThrownBy(() -> knowledge.replace(accountId, knowledgeBaseId, uploaded.id(),
				"manual-v3.txt", "Third synthetic policy.".getBytes(StandardCharsets.UTF_8)))
			.isInstanceOf(KnowledgeApiException.class)
			.extracting(exception -> ((KnowledgeApiException) exception).code())
			.isEqualTo("ingestion_in_progress");
		assertThat(jdbc.sql("""
				select count(*) from knowledge_document_version where document_id = :documentId
				""")
			.param("documentId", uploaded.id())
			.query(Long.class)
			.single()).isEqualTo(2);
		assertThat(knowledge.document(accountId, knowledgeBaseId, uploaded.id()).activeVersionId())
			.isEqualTo(ready.activeVersionId());
	}

	@Test
	void startupRecoveryFailsUnfinishedCandidatesAndKeepsTheActiveVersion() throws Exception {
		UUID accountId = createAccount("knowledge-recovery");
		UUID knowledgeBaseId = knowledge.create(accountId, "Recovery library").id();
		DocumentView uploaded = knowledge.upload(accountId, knowledgeBaseId, "manual.txt",
				"Active synthetic policy.".getBytes(StandardCharsets.UTF_8));
		DocumentView ready = awaitDocument(accountId, knowledgeBaseId, uploaded.id(), "READY");
		insertVersion(uploaded.id(), 2, "UPLOADED", null, "Interrupted synthetic replacement.");

		UUID unfinishedDocumentId = UUID.randomUUID();
		jdbc.sql("""
				insert into knowledge_document
					(id, knowledge_base_id, account_id, filename, status,
						active_version_id, created_at, updated_at)
				values (:id, :knowledgeBaseId, :accountId, 'unfinished.txt', 'UPLOADED',
					null, now(), now())
				""")
			.param("id", unfinishedDocumentId)
			.param("knowledgeBaseId", knowledgeBaseId)
			.param("accountId", accountId)
			.update();
		insertVersion(unfinishedDocumentId, 1, "UPLOADED", null,
				"Interrupted initial synthetic policy.");

		ingestion.recoverInterruptedIngestion();

		DocumentView recoveredActive = knowledge.document(accountId, knowledgeBaseId, uploaded.id());
		assertThat(recoveredActive.status()).isEqualTo("READY");
		assertThat(recoveredActive.activeVersionId()).isEqualTo(ready.activeVersionId());
		assertThat(recoveredActive.versionStatus()).isEqualTo("FAILED");
		assertThat(recoveredActive.failureCode()).isEqualTo("ingestion_interrupted");
		assertThat(knowledge.document(accountId, knowledgeBaseId, unfinishedDocumentId).status())
			.isEqualTo("FAILED");
	}

	private DocumentView awaitDocument(UUID accountId, UUID knowledgeBaseId, UUID documentId,
			String expectedStatus) throws InterruptedException {
		Instant deadline = Instant.now().plus(Duration.ofSeconds(5));
		DocumentView latest = null;
		while (Instant.now().isBefore(deadline)) {
			latest = knowledge.document(accountId, knowledgeBaseId, documentId);
			if (expectedStatus.equals(latest.status())) {
				return latest;
			}
			Thread.sleep(25);
		}
		throw new AssertionError("Document did not reach " + expectedStatus + ": " + latest);
	}

	private DocumentView awaitVersionStatus(UUID accountId, UUID knowledgeBaseId,
			UUID documentId, String expectedStatus) throws InterruptedException {
		Instant deadline = Instant.now().plus(Duration.ofSeconds(5));
		DocumentView latest = null;
		while (Instant.now().isBefore(deadline)) {
			latest = knowledge.document(accountId, knowledgeBaseId, documentId);
			if (expectedStatus.equals(latest.versionStatus())) {
				return latest;
			}
			Thread.sleep(25);
		}
		throw new AssertionError("Version did not reach " + expectedStatus + ": " + latest);
	}

	private DocumentView awaitReadyVersion(UUID accountId, UUID knowledgeBaseId,
			UUID documentId, int versionNumber) throws InterruptedException {
		Instant deadline = Instant.now().plus(Duration.ofSeconds(5));
		DocumentView latest = null;
		while (Instant.now().isBefore(deadline)) {
			latest = knowledge.document(accountId, knowledgeBaseId, documentId);
			if (latest.versionNumber() == versionNumber && "READY".equals(latest.versionStatus())) {
				return latest;
			}
			Thread.sleep(25);
		}
		throw new AssertionError("Version " + versionNumber + " did not become READY: " + latest);
	}

	private void insertVersion(UUID documentId, int versionNumber, String status,
			String failureCode, String text) {
		byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
		jdbc.sql("""
				insert into knowledge_document_version
					(id, document_id, version_number, content_type, byte_size,
						content_sha256, content_bytes, content_text, status, failure_code,
						created_at, updated_at)
				values (:id, :documentId, :versionNumber, 'text/plain', :byteSize,
					repeat('a', 64), :bytes, :text, :status, :failureCode, now(), now())
				""")
			.param("id", UUID.randomUUID())
			.param("documentId", documentId)
			.param("versionNumber", versionNumber)
			.param("byteSize", bytes.length)
			.param("bytes", bytes)
			.param("text", text)
			.param("status", status)
			.param("failureCode", failureCode)
			.update();
	}
}
