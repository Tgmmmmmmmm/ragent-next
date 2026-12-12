package dev.ragent.next.knowledge;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import dev.ragent.next.lifecycle.ExecutionDrain;
import dev.ragent.next.lifecycle.RuntimeExecutionGuard;
import dev.ragent.next.lifecycle.RuntimeGuardUnavailableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class KnowledgeIngestionService implements ExecutionDrain {

	private static final Logger log = LoggerFactory.getLogger(KnowledgeIngestionService.class);
	private static final int MAX_CHUNK_INSERT_BATCH = 64;
	static final int MAX_PENDING_INGESTIONS = 8;

	private final JdbcClient jdbc;
	private final TransactionTemplate transaction;
	private final KnowledgeEmbeddingClient embeddings;
	private final KnowledgeChunker chunker;
	private final KnowledgeIngestionProperties properties;
	private final RuntimeExecutionGuard ownership;
	private final Clock clock;
	private final ThreadPoolExecutor executor;
	private final Semaphore availableSlots = new Semaphore(MAX_PENDING_INGESTIONS + 1, true);
	private final AtomicInteger activeReservations = new AtomicInteger();
	private final Object reservationMonitor = new Object();
	private final ConcurrentHashMap<UUID, ScheduledWork> scheduled = new ConcurrentHashMap<>();
	private final AtomicBoolean accepting = new AtomicBoolean(true);
	private final AtomicBoolean shutdownRequested = new AtomicBoolean();
	private final AtomicBoolean shutdownStarted = new AtomicBoolean();

	KnowledgeIngestionService(JdbcClient jdbc, PlatformTransactionManager transactionManager,
			KnowledgeEmbeddingClient embeddings, KnowledgeIngestionProperties properties,
			RuntimeExecutionGuard ownership, Clock clock) {
		this.jdbc = jdbc;
		this.transaction = new TransactionTemplate(transactionManager);
		this.embeddings = embeddings;
		this.chunker = new KnowledgeChunker(properties.targetCodePoints(),
				properties.maxCodePoints(), properties.overlapCodePoints());
		this.properties = properties;
		this.ownership = ownership;
		this.clock = clock;
		this.executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
				// One extra slot covers the interval after a task releases its permit but
				// before the sole worker returns and dequeues the next task.
				new ArrayBlockingQueue<>(MAX_PENDING_INGESTIONS + 1), runnable -> {
					Thread thread = new Thread(runnable, "knowledge-ingestion");
					thread.setDaemon(false);
					return thread;
				}, new ThreadPoolExecutor.AbortPolicy());
	}

	@PostConstruct
	void recoverInterruptedIngestion() {
		if (!properties.recoverInterruptedOnStartup()) {
			return;
		}
		transaction.executeWithoutResult(status -> {
			int versions = jdbc.sql("""
					update knowledge_document_version
					set status = 'FAILED',
						failure_code = 'ingestion_interrupted',
						updated_at = :now
					where status in ('UPLOADED', 'PROCESSING')
					""")
				.param("now", Timestamp.from(clock.instant()))
				.update();
			int documents = jdbc.sql("""
					update knowledge_document
					set status = case
							when active_version_id is null then 'FAILED'
							else 'READY'
						end,
						updated_at = :now
					where status in ('UPLOADED', 'PROCESSING')
					""")
				.param("now", Timestamp.from(clock.instant()))
				.update();
			if (versions > 0 || documents > 0) {
				log.info("Recovered {} interrupted knowledge versions and {} documents", versions,
						documents);
			}
		});
	}

	public boolean schedule(UUID documentId, UUID versionId) {
		Reservation reservation = reserve();
		if (reservation == null) {
			markFailed(documentId, versionId, "ingestion_busy");
			return false;
		}
		return schedule(documentId, versionId, reservation);
	}

	Reservation reserve() {
		synchronized (reservationMonitor) {
			if (!accepting.get() || !availableSlots.tryAcquire()) {
				return null;
			}
			activeReservations.incrementAndGet();
			return new Reservation();
		}
	}

	boolean schedule(UUID documentId, UUID versionId, Reservation reservation) {
		if (reservation == null) {
			return false;
		}
		ScheduledWork work = new ScheduledWork(documentId, versionId, reservation);
		if (scheduled.putIfAbsent(versionId, work) != null) {
			reservation.close();
			return false;
		}
		try {
			executor.execute(() -> {
				if (!work.start()) {
					scheduled.remove(versionId, work);
					return;
				}
				try {
					try (RuntimeExecutionGuard.Permit ignored = ownership.acquire()) {
						ingest(documentId, versionId);
					}
					catch (RuntimeGuardUnavailableException exception) {
						log.warn("Knowledge ingestion stopped because runtime ownership is unavailable");
					}
				}
				finally {
					scheduled.remove(versionId);
					reservation.releaseSlot();
				}
			});
			if (!reservation.commit()) {
				throw new IllegalStateException("Knowledge ingestion reservation was already released");
			}
			return true;
		}
		catch (RejectedExecutionException exception) {
			scheduled.remove(versionId);
			reservation.close();
			markFailed(documentId, versionId, "ingestion_busy");
			return false;
		}
	}

	public boolean hasRunningIngestion() {
		return !scheduled.isEmpty() || activeReservations.get() > 0;
	}

	@PreDestroy
	void shutdown() {
		shutdownAndAwait(System.nanoTime() + properties.shutdownTimeout().toNanos());
	}

	@Override
	public boolean shutdownAndAwait(long deadlineNanos) {
		synchronized (reservationMonitor) {
			accepting.set(false);
		}
		shutdownRequested.set(true);
		while (activeReservations.get() > 0 && System.nanoTime() < deadlineNanos) {
			long remainingNanos = deadlineNanos - System.nanoTime();
			if (remainingNanos <= 0 || !sleep(Duration.ofNanos(
					Math.min(remainingNanos, Duration.ofMillis(25).toNanos())))) {
				break;
			}
		}
		if (shutdownStarted.compareAndSet(false, true)) {
			executor.shutdownNow();
			scheduled.forEach((versionId, work) -> {
				if (work.cancelBeforeStart()) {
					scheduled.remove(versionId, work);
					markQueuedInterrupted(work);
					work.reservation().releaseSlot();
				}
			});
		}
		long remainingNanos = deadlineNanos - System.nanoTime();
		if (remainingNanos <= 0) {
			return executor.isTerminated();
		}
		try {
			boolean terminated = executor.awaitTermination(remainingNanos,
					TimeUnit.NANOSECONDS);
			if (!terminated) {
				log.warn("Knowledge ingestion did not confirm worker exit before shutdown deadline");
			}
			return terminated;
		}
		catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	private boolean sleep(Duration duration) {
		try {
			Thread.sleep(duration);
			return true;
		}
		catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	private void ingest(UUID documentId, UUID versionId) {
		if (shutdownRequested.get()) {
			return;
		}
		Instant deadline = clock.instant().plus(properties.deadline());
		try {
			WorkItem work = transaction.execute(status -> prepare(documentId, versionId));
			if (work == null) {
				return;
			}
			List<KnowledgeChunk> chunks = chunker.chunk(work.text());
			if (chunks.isEmpty()) {
				fail(documentId, versionId, "empty_chunk_set");
				return;
			}
			if (chunks.size() > properties.maxChunksPerDocument()) {
				fail(documentId, versionId, "document_chunk_limit");
				return;
			}
			if (!clock.instant().isBefore(deadline)) {
				fail(documentId, versionId, "ingestion_deadline_exceeded");
				return;
			}
			KnowledgeEmbeddingClient.EmbeddingResult result;
			try {
				result = embeddings.embed(chunks.stream().map(KnowledgeChunk::text).toList(),
						deadline);
			}
			catch (RuntimeException exception) {
				if (shutdownRequested.get()) {
					log.warn("Keeping ingested version {} as PROCESSING because shutdown interrupted "
							+ "an uncertain embedding request", versionId);
					return;
				}
				throw exception;
			}
			if (result.vectors().size() != chunks.size()
					|| !result.identity().equals(embeddings.identity())
					|| !clock.instant().isBefore(deadline)) {
				fail(documentId, versionId, "embedding_result_invalid");
				return;
			}
			activate(documentId, versionId, work, chunks, result);
		}
		catch (IngestionFailure exception) {
			markFailed(documentId, versionId, exception.code);
		}
		catch (ChunkLimitExceeded exception) {
			markFailed(documentId, versionId, "account_chunk_limit");
		}
		catch (KnowledgeApiException exception) {
			if ("inference_unavailable".equals(exception.code())) {
				log.warn("Keeping version {} as PROCESSING because Ollama exit was not confirmed",
						versionId);
				return;
			}
			markFailed(documentId, versionId,
					"inference_busy".equals(exception.code()) ? "ingestion_busy" : "ingestion_failed");
		}
		catch (RuntimeException exception) {
			log.warn("Knowledge ingestion failed for document {} version {}", documentId,
					versionId, exception);
			markFailed(documentId, versionId, "ingestion_failed");
		}
	}

	private WorkItem prepare(UUID documentId, UUID versionId) {
		Optional<UUID> accountId = jdbc.sql("""
				select account_id from knowledge_document where id = :documentId
				""")
			.param("documentId", documentId)
			.query(UUID.class)
			.optional();
		if (accountId.isEmpty() || !lockEnabledAccount(accountId.get())) {
			return null;
		}
		WorkRow row = jdbc.sql("""
				select d.account_id, d.knowledge_base_id, b.account_id as base_account_id,
					v.content_text, v.status
				from knowledge_document d
				join knowledge_base b on b.id = d.knowledge_base_id
				join knowledge_document_version v on v.document_id = d.id
				where d.id = :documentId
					and v.id = :versionId
					and b.account_id = d.account_id
				for update of d, b, v
				""")
			.param("documentId", documentId)
			.param("versionId", versionId)
			.query((rs, index) -> new WorkRow(rs.getObject("account_id", UUID.class),
					rs.getObject("knowledge_base_id", UUID.class),
					rs.getObject("base_account_id", UUID.class), rs.getString("content_text"),
					rs.getString("status")))
			.optional()
			.orElse(null);
		if (row == null || row.baseAccountId().equals(row.accountId()) == false
				|| (!"UPLOADED".equals(row.status()) && !"FAILED".equals(row.status()))) {
			return null;
		}
		Timestamp now = Timestamp.from(clock.instant());
		jdbc.sql("""
				update knowledge_document_version
				set status = 'PROCESSING', failure_code = null, updated_at = :now
				where id = :versionId and status in ('UPLOADED', 'FAILED')
				""")
			.param("now", now)
			.param("versionId", versionId)
			.update();
		jdbc.sql("""
				update knowledge_document
				set status = case when active_version_id is null then 'PROCESSING' else 'READY' end,
					updated_at = :now
				where id = :documentId
				""")
			.param("now", now)
			.param("documentId", documentId)
			.update();
		return new WorkItem(row.accountId(), row.knowledgeBaseId(), row.text());
	}

	private void activate(UUID documentId, UUID versionId, WorkItem work,
			List<KnowledgeChunk> chunks, KnowledgeEmbeddingClient.EmbeddingResult result) {
		transaction.executeWithoutResult(status -> {
			if (!lockEnabledAccount(work.accountId())) {
				throw new IllegalStateException("Account became inactive during ingestion");
			}
			DocumentRow document = jdbc.sql("""
					select d.knowledge_base_id, d.account_id
					from knowledge_document d
					join knowledge_base b on b.id = d.knowledge_base_id
					where d.id = :documentId and b.account_id = :accountId
					for update of d, b
					""")
				.param("documentId", documentId)
				.param("accountId", work.accountId())
				.query((rs, row) -> new DocumentRow(
						rs.getObject("knowledge_base_id", UUID.class),
						rs.getObject("account_id", UUID.class)))
				.optional()
				.orElse(null);
			if (document == null || !document.knowledgeBaseId().equals(work.knowledgeBaseId())) {
				status.setRollbackOnly();
				return;
			}
			String versionStatus = jdbc.sql("""
					select status from knowledge_document_version
					where id = :versionId and document_id = :documentId
					for update
					""")
				.param("versionId", versionId)
				.param("documentId", documentId)
				.query(String.class)
				.optional()
				.orElse(null);
			if (!"PROCESSING".equals(versionStatus)) {
				status.setRollbackOnly();
				return;
			}
			long accountChunks = jdbc.sql("""
					select count(*)
					from knowledge_chunk c
					join knowledge_document_version v on v.id = c.version_id
					join knowledge_document d on d.id = v.document_id
					where d.account_id = :accountId
					""")
				.param("accountId", work.accountId())
				.query(Long.class)
				.single();
			if (accountChunks + chunks.size() > properties.maxChunksPerAccount()) {
				throw new ChunkLimitExceeded();
			}
			jdbc.sql("delete from knowledge_chunk where version_id = :versionId")
				.param("versionId", versionId)
				.update();
			Timestamp now = Timestamp.from(clock.instant());
			for (int start = 0; start < chunks.size(); start += MAX_CHUNK_INSERT_BATCH) {
				insertChunks(versionId, chunks.subList(start,
						Math.min(chunks.size(), start + MAX_CHUNK_INSERT_BATCH)),
						result.vectors(), now);
			}
			var identity = result.identity();
			jdbc.sql("""
					update knowledge_document_version
					set status = 'READY',
						embedding_provider = :provider,
						embedding_model = :model,
						embedding_model_digest = :digest,
						embedding_dimension = :dimension,
						embedding_input_strategy = :inputStrategy,
						chunk_count = :chunkCount,
						failure_code = null,
						updated_at = :now
					where id = :versionId and status = 'PROCESSING'
					""")
				.param("provider", identity.provider())
				.param("model", identity.model())
				.param("digest", identity.digest())
				.param("dimension", identity.dimension())
				.param("inputStrategy", identity.inputStrategy())
				.param("chunkCount", chunks.size())
				.param("now", now)
				.param("versionId", versionId)
				.update();
			jdbc.sql("""
					update knowledge_document
					set active_version_id = :versionId, status = 'READY', updated_at = :now
					where id = :documentId
					""")
				.param("versionId", versionId)
				.param("now", now)
				.param("documentId", documentId)
				.update();
			jdbc.sql("""
					update knowledge_base set updated_at = :now
					where id = :knowledgeBaseId and account_id = :accountId
					""")
				.param("now", now)
				.param("knowledgeBaseId", work.knowledgeBaseId())
				.param("accountId", work.accountId())
				.update();
		});
	}

	private void insertChunks(UUID versionId, List<KnowledgeChunk> chunks, List<float[]> vectors,
			Timestamp now) {
		for (KnowledgeChunk chunk : chunks) {
			jdbc.sql("""
					insert into knowledge_chunk
						(id, version_id, chunk_index, content_text, start_offset, end_offset,
							embedding, created_at)
					values (:id, :versionId, :chunkIndex, :text, :startOffset, :endOffset,
						cast(:embedding as vector), :now)
					""")
				.param("id", UUID.randomUUID())
				.param("versionId", versionId)
				.param("chunkIndex", chunk.index())
				.param("text", chunk.text())
				.param("startOffset", chunk.startOffset())
				.param("endOffset", chunk.endOffset())
				.param("embedding", KnowledgeVectors.literal(vectors.get(chunk.index())))
				.param("now", now)
				.update();
		}
	}

	private void fail(UUID documentId, UUID versionId, String code) {
		throw new IngestionFailure(code);
	}

	private void markFailed(UUID documentId, UUID versionId, String code) {
		try {
			transaction.executeWithoutResult(status -> {
				Timestamp now = Timestamp.from(clock.instant());
				int version = jdbc.sql("""
						update knowledge_document_version
						set status = 'FAILED', failure_code = :code, updated_at = :now
						where id = :versionId and document_id = :documentId
							and status in ('UPLOADED', 'PROCESSING', 'FAILED')
						""")
					.param("code", code)
					.param("now", now)
					.param("versionId", versionId)
					.param("documentId", documentId)
					.update();
				if (version == 1) {
					jdbc.sql("""
							update knowledge_document
							set status = case
									when active_version_id is null then 'FAILED'
									else 'READY'
								end,
								updated_at = :now
							where id = :documentId
							""")
						.param("now", now)
						.param("documentId", documentId)
						.update();
				}
			});
		}
		catch (RuntimeException exception) {
			log.warn("Unable to mark knowledge version {} as failed", versionId, exception);
		}
	}

	private void markQueuedInterrupted(ScheduledWork work) {
		try {
			transaction.executeWithoutResult(status -> {
				Timestamp now = Timestamp.from(clock.instant());
				int version = jdbc.sql("""
						update knowledge_document_version
						set status = 'FAILED',
							failure_code = 'ingestion_interrupted',
							updated_at = :now
						where id = :versionId and document_id = :documentId
							and status = 'UPLOADED'
						""")
					.param("now", now)
					.param("versionId", work.versionId())
					.param("documentId", work.documentId())
					.update();
				if (version == 1) {
					jdbc.sql("""
							update knowledge_document
							set status = case
									when active_version_id is null then 'FAILED'
									else 'READY'
								end,
								updated_at = :now
							where id = :documentId
							""")
						.param("now", now)
						.param("documentId", work.documentId())
						.update();
				}
			});
		}
		catch (RuntimeException exception) {
			log.warn("Unable to mark queued knowledge version {} as interrupted",
					work.versionId(), exception);
		}
	}

	private boolean lockEnabledAccount(UUID accountId) {
		return jdbc.sql("select enabled from account where id = :accountId for update")
			.param("accountId", accountId)
			.query(Boolean.class)
			.optional()
			.orElse(false);
	}

	private record WorkRow(UUID accountId, UUID knowledgeBaseId, UUID baseAccountId,
			String text, String status) {
	}

	private record WorkItem(UUID accountId, UUID knowledgeBaseId, String text) {
	}

	private static final class ScheduledWork {

		private final UUID documentId;
		private final UUID versionId;
		private final Reservation reservation;
		private final AtomicInteger state = new AtomicInteger();

		private ScheduledWork(UUID documentId, UUID versionId, Reservation reservation) {
			this.documentId = documentId;
			this.versionId = versionId;
			this.reservation = reservation;
		}

		private boolean start() {
			return state.compareAndSet(0, 1);
		}

		private boolean cancelBeforeStart() {
			return state.compareAndSet(0, 2);
		}

		private UUID documentId() {
			return documentId;
		}

		private UUID versionId() {
			return versionId;
		}

		private Reservation reservation() {
			return reservation;
		}
	}

	final class Reservation implements AutoCloseable {

		private final AtomicBoolean active = new AtomicBoolean(true);

		private boolean commit() {
			if (!active.compareAndSet(true, false)) {
				return false;
			}
			activeReservations.decrementAndGet();
			return true;
		}

		private void releaseSlot() {
			availableSlots.release();
		}

		@Override
		public void close() {
			if (active.compareAndSet(true, false)) {
				activeReservations.decrementAndGet();
				releaseSlot();
			}
		}
	}

	private record DocumentRow(UUID knowledgeBaseId, UUID accountId) {
	}

	private static final class ChunkLimitExceeded extends RuntimeException {
	}

	private final class IngestionFailure extends RuntimeException {

		private final String code;

		private IngestionFailure(String code) {
			super(code);
			this.code = code;
		}
	}
}
