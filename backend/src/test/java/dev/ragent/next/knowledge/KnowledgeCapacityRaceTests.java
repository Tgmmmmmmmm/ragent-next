package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class KnowledgeCapacityRaceTests extends KnowledgeIntegrationTest {

	@MockitoSpyBean
	private KnowledgeIngestionService spiedIngestion;

	@Test
	void rejectedReplaceDoesNotClobberANewerAcceptedReplace() throws Exception {
		Fixture fixture = fixture();
		Race race = rejectFirstSchedule();
		ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			Future<Throwable> rejected = executor.submit(() -> replaceFailure(fixture, "a.txt"));
			assertThat(race.entered().await(5, TimeUnit.SECONDS)).isTrue();

			DocumentView accepted = knowledge.replace(fixture.accountId(), fixture.knowledgeBaseId(),
					fixture.documentId(), "b.txt",
					"Synthetic b".getBytes(StandardCharsets.UTF_8));
			assertThat(accepted.filename()).isEqualTo("b.txt");

			race.release().countDown();
			assertThat(rejected.get(5, TimeUnit.SECONDS))
				.isInstanceOf(KnowledgeApiException.class)
				.extracting(exception -> ((KnowledgeApiException) exception).code())
				.isEqualTo("ingestion_busy");
			DocumentView ready = awaitVersion(fixture, 3);
			assertThat(ready.filename()).isEqualTo("b.txt");
			assertThat(ready.versionNumber()).isEqualTo(3);
			assertThat(versionNumbers(fixture)).containsExactly(1, 3);
		}
		finally {
			race.release().countDown();
			executor.shutdownNow();
		}
	}

	@Test
	void rejectedReplaceDoesNotClobberAnAcceptedRetry() throws Exception {
		Fixture fixture = fixture();
		Race race = rejectFirstSchedule();
		ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			Future<Throwable> rejected = executor.submit(() -> replaceFailure(fixture, "a.txt"));
			assertThat(race.entered().await(5, TimeUnit.SECONDS)).isTrue();

			DocumentView accepted = knowledge.retryIngestion(fixture.accountId(),
					fixture.knowledgeBaseId(), fixture.documentId());
			assertThat(accepted.filename()).isEqualTo("a.txt");

			race.release().countDown();
			assertThat(rejected.get(5, TimeUnit.SECONDS))
				.isInstanceOf(KnowledgeApiException.class)
				.extracting(exception -> ((KnowledgeApiException) exception).code())
				.isEqualTo("ingestion_busy");
			DocumentView ready = awaitVersion(fixture, 2);
			assertThat(ready.filename()).isEqualTo("a.txt");
			assertThat(ready.activeVersionId()).isNotNull();
			assertThat(versionNumbers(fixture)).containsExactly(1, 2);
		}
		finally {
			race.release().countDown();
			executor.shutdownNow();
		}
	}

	private Fixture fixture() throws Exception {
		UUID accountId = createAccount("knowledge-capacity-race-" + UUID.randomUUID());
		UUID knowledgeBaseId = knowledge.create(accountId, "Capacity race").id();
		DocumentView original = knowledge.upload(accountId, knowledgeBaseId, "original.txt",
				"Synthetic original".getBytes(StandardCharsets.UTF_8));
		awaitVersion(new Fixture(accountId, knowledgeBaseId, original.id()), 1);
		return new Fixture(accountId, knowledgeBaseId, original.id());
	}

	private Race rejectFirstSchedule() throws InterruptedException {
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AtomicInteger calls = new AtomicInteger();
		doAnswer(invocation -> {
			if (calls.incrementAndGet() == 1) {
				UUID documentId = invocation.getArgument(0);
				UUID versionId = invocation.getArgument(1);
				markRejected(documentId, versionId);
				entered.countDown();
				release.await();
				return false;
			}
			return invocation.callRealMethod();
		}).when(spiedIngestion).schedule(any(UUID.class), any(UUID.class));
		return new Race(entered, release);
	}

	private Throwable replaceFailure(Fixture fixture, String filename) {
		try {
			knowledge.replace(fixture.accountId(), fixture.knowledgeBaseId(),
					fixture.documentId(), filename,
					("Synthetic " + filename).getBytes(StandardCharsets.UTF_8));
			return null;
		}
		catch (Throwable exception) {
			return exception;
		}
	}

	private void markRejected(UUID documentId, UUID versionId) {
		Timestamp now = Timestamp.from(Instant.now());
		jdbc.sql("""
				update knowledge_document_version
				set status = 'FAILED', failure_code = 'ingestion_busy', updated_at = :now
				where id = :versionId and document_id = :documentId
				""")
			.param("now", now)
			.param("versionId", versionId)
			.param("documentId", documentId)
			.update();
		jdbc.sql("""
				update knowledge_document
				set status = case when active_version_id is null then 'FAILED' else 'READY' end,
					updated_at = :now
				where id = :documentId
				""")
			.param("now", now)
			.param("documentId", documentId)
			.update();
	}

	private DocumentView awaitVersion(Fixture fixture, int versionNumber) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (System.nanoTime() < deadline) {
			DocumentView document = knowledge.document(fixture.accountId(), fixture.knowledgeBaseId(),
					fixture.documentId());
			if ("READY".equals(document.status()) && document.versionNumber() == versionNumber) {
				return document;
			}
			Thread.sleep(25);
		}
		throw new AssertionError("Knowledge version " + versionNumber + " did not become READY");
	}

	private java.util.List<Integer> versionNumbers(Fixture fixture) {
		return jdbc.sql("""
				select version_number from knowledge_document_version
				where document_id = :documentId order by version_number
				""")
			.param("documentId", fixture.documentId())
			.query(Integer.class)
			.list();
	}

	private record Fixture(UUID accountId, UUID knowledgeBaseId, UUID documentId) {
	}

	private record Race(CountDownLatch entered, CountDownLatch release) {
	}
}
