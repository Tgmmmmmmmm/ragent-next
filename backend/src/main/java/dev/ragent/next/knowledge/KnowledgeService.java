package dev.ragent.next.knowledge;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class KnowledgeService {

	private static final int MAX_PAGE_SIZE = 50;
	private static final int MAX_PAGE = 100_000;

	private final JdbcClient jdbc;
	private final TransactionTemplate transaction;
	private final KnowledgeIngestionService ingestion;
	private final Clock clock;

	public KnowledgeService(JdbcClient jdbc, PlatformTransactionManager transactionManager,
			KnowledgeIngestionService ingestion, Clock clock) {
		this.jdbc = jdbc;
		this.transaction = new TransactionTemplate(transactionManager);
		this.ingestion = ingestion;
		this.clock = clock;
	}

	public KnowledgeBaseView create(UUID accountId, String rawName) {
		String name = KnowledgeFilePolicy.validateName(rawName);
		return transaction.execute(status -> {
			lockActiveAccount(accountId);
			lockKnowledgeWrite();
			KnowledgeLimits.checkCreate(new KnowledgeLimits.Usage(
					count("select count(*) from knowledge_base where account_id = :accountId",
							"accountId", accountId),
					count("select count(*) from knowledge_base"),
					0, 0, 0, 0, 0, 0));
			UUID id = UUID.randomUUID();
			Instant now = clock.instant();
			jdbc.sql("""
					insert into knowledge_base (id, account_id, name, created_at, updated_at)
					values (:id, :accountId, :name, :now, :now)
					""")
				.param("id", id)
				.param("accountId", accountId)
				.param("name", name)
				.param("now", Timestamp.from(now))
				.update();
			return new KnowledgeBaseView(id, name, 0, now, now);
		});
	}

	public PageResult<KnowledgeBaseView> list(UUID accountId, int page, int size) {
		validatePaging(page, size);
		long total = jdbc.sql("""
				select count(*) from knowledge_base where account_id = :accountId
				""")
			.param("accountId", accountId)
			.query(Long.class)
			.single();
		List<KnowledgeBaseView> items = jdbc.sql("""
				select kb.id, kb.name, kb.created_at, kb.updated_at,
					(select count(*) from knowledge_document d
						where d.knowledge_base_id = kb.id and d.account_id = kb.account_id)
						as document_count
				from knowledge_base kb
				where kb.account_id = :accountId
				order by kb.updated_at desc, kb.id
				limit :limit offset :offset
				""")
			.param("accountId", accountId)
			.param("limit", size)
			.param("offset", (long) page * size)
			.query((rs, row) -> new KnowledgeBaseView(rs.getObject("id", UUID.class),
					rs.getString("name"), rs.getLong("document_count"),
					rs.getTimestamp("created_at").toInstant(),
					rs.getTimestamp("updated_at").toInstant()))
			.list();
		return new PageResult<>(List.copyOf(items), total, page, size);
	}

	public KnowledgeBaseView get(UUID accountId, UUID knowledgeBaseId) {
		return findBase(accountId, knowledgeBaseId)
			.orElseThrow(KnowledgeApiException::notFound);
	}

	public KnowledgeBaseView rename(UUID accountId, UUID knowledgeBaseId, String rawName) {
		String name = KnowledgeFilePolicy.validateName(rawName);
		return transaction.execute(status -> {
			lockActiveAccount(accountId);
			BaseRow existing = lockBase(accountId, knowledgeBaseId);
			Instant now = clock.instant();
			jdbc.sql("""
					update knowledge_base set name = :name, updated_at = :now
					where id = :id and account_id = :accountId
					""")
				.param("name", name)
				.param("now", Timestamp.from(now))
				.param("id", knowledgeBaseId)
				.param("accountId", accountId)
				.update();
			return new KnowledgeBaseView(knowledgeBaseId, name,
					documentCount(accountId, knowledgeBaseId), existing.createdAt(), now);
		});
	}

	public void delete(UUID accountId, UUID knowledgeBaseId) {
		transaction.executeWithoutResult(status -> {
			lockActiveAccount(accountId);
			lockBase(accountId, knowledgeBaseId);
			jdbc.sql("delete from knowledge_base where id = :id and account_id = :accountId")
				.param("id", knowledgeBaseId)
				.param("accountId", accountId)
				.update();
		});
	}

	public DocumentView upload(UUID accountId, UUID knowledgeBaseId, String filename,
			byte[] content) {
		KnowledgeFilePolicy.ValidatedFile file = KnowledgeFilePolicy.validate(filename, content);
		UploadResult result = transaction.execute(status -> {
			lockActiveAccount(accountId);
			lockKnowledgeWrite();
			lockBase(accountId, knowledgeBaseId);
			Instant now = clock.instant();
			UUID documentId = UUID.randomUUID();
			UUID versionId = UUID.randomUUID();
			KnowledgeLimits.checkUpload(new KnowledgeLimits.Usage(
					0, 0,
					count("select count(*) from knowledge_document where account_id = :accountId",
							"accountId", accountId),
					count("select count(*) from knowledge_document"),
					count("select count(*) from knowledge_document_version where document_id = :documentId",
							"documentId", documentId),
					count("select count(*) from knowledge_document_version"),
					sum("select coalesce(sum(v.byte_size), 0) from knowledge_document_version v "
							+ "join knowledge_document d on d.id = v.document_id "
							+ "where d.account_id = :accountId", "accountId", accountId),
					sum("select coalesce(sum(byte_size), 0) from knowledge_document_version")),
				file.bytes().length);
			jdbc.sql("""
					insert into knowledge_document
						(id, knowledge_base_id, account_id, filename, status,
							active_version_id, created_at, updated_at)
					values (:id, :knowledgeBaseId, :accountId, :filename, 'UPLOADED',
						null, :now, :now)
					""")
				.param("id", documentId)
				.param("knowledgeBaseId", knowledgeBaseId)
				.param("accountId", accountId)
				.param("filename", file.filename())
				.param("now", Timestamp.from(now))
				.update();
			jdbc.sql("""
					insert into knowledge_document_version
						(id, document_id, version_number, content_type, byte_size,
							content_sha256, content_bytes, content_text, status, created_at,
							updated_at)
					values (:id, :documentId, 1, :contentType, :byteSize,
						:sha256, :bytes, :text, 'UPLOADED', :now, :now)
					""")
				.param("id", versionId)
				.param("documentId", documentId)
				.param("contentType", file.contentType())
				.param("byteSize", file.bytes().length)
				.param("sha256", file.sha256())
				.param("bytes", file.bytes())
				.param("text", file.text())
				.param("now", Timestamp.from(now))
				.update();
			touchBase(accountId, knowledgeBaseId, now);
			return new UploadResult(documentId, knowledgeBaseId, versionId);
		});
		if (!ingestion.schedule(result.documentId(), result.versionId())) {
			compensateRejectedUpload(accountId, knowledgeBaseId, result.documentId(),
					result.versionId());
			throw ingestionBusy();
		}
		return document(accountId, knowledgeBaseId, result.documentId());
	}

	public DocumentView replace(UUID accountId, UUID knowledgeBaseId, UUID documentId,
			String filename, byte[] content) {
		KnowledgeFilePolicy.ValidatedFile file = KnowledgeFilePolicy.validate(filename, content);
		ReplaceResult result = transaction.execute(status -> {
			lockActiveAccount(accountId);
			lockKnowledgeWrite();
			lockBase(accountId, knowledgeBaseId);
			lockDocument(accountId, knowledgeBaseId, documentId);
			DocumentState previous = jdbc.sql("""
					select filename, status, active_version_id from knowledge_document
					where id = :documentId and account_id = :accountId
					for update
					""")
				.param("documentId", documentId)
				.param("accountId", accountId)
				.query((rs, row) -> new DocumentState(rs.getString("filename"),
						rs.getString("status"),
						rs.getObject("active_version_id", UUID.class)))
				.single();
			String latestVersionStatus = jdbc.sql("""
					select status from knowledge_document_version
					where document_id = :documentId
					order by version_number desc
					limit 1
					for update
					""")
				.param("documentId", documentId)
				.query(String.class)
				.optional()
				.orElseThrow(KnowledgeApiException::notFound);
			if ("UPLOADED".equals(latestVersionStatus)
					|| "PROCESSING".equals(latestVersionStatus)) {
				throw KnowledgeApiException.limit("ingestion_in_progress",
						"The document already has an ingestion candidate in progress.");
			}
			Instant now = clock.instant();
			UUID versionId = UUID.randomUUID();
			KnowledgeLimits.checkUpload(new KnowledgeLimits.Usage(
					0, 0, 0, 0,
					count("select count(*) from knowledge_document_version where document_id = :documentId",
							"documentId", documentId),
					count("select count(*) from knowledge_document_version"),
					sum("select coalesce(sum(v.byte_size), 0) from knowledge_document_version v "
							+ "join knowledge_document d on d.id = v.document_id "
							+ "where d.account_id = :accountId", "accountId", accountId),
					sum("select coalesce(sum(byte_size), 0) from knowledge_document_version")),
				file.bytes().length);
			int versionNumber = jdbc.sql("""
					select coalesce(max(version_number), 0) + 1
					from knowledge_document_version where document_id = :documentId
					""")
				.param("documentId", documentId)
				.query(Integer.class)
				.single();
			jdbc.sql("""
					insert into knowledge_document_version
						(id, document_id, version_number, content_type, byte_size,
							content_sha256, content_bytes, content_text, status, created_at,
							updated_at)
					values (:id, :documentId, :versionNumber, :contentType, :byteSize,
						:sha256, :bytes, :text, 'UPLOADED', :now, :now)
					""")
				.param("id", versionId)
				.param("documentId", documentId)
				.param("versionNumber", versionNumber)
				.param("contentType", file.contentType())
				.param("byteSize", file.bytes().length)
				.param("sha256", file.sha256())
				.param("bytes", file.bytes())
				.param("text", file.text())
				.param("now", Timestamp.from(now))
				.update();
			jdbc.sql("""
					update knowledge_document
					set filename = :filename,
						status = case when active_version_id is null then 'PROCESSING' else 'READY' end,
						updated_at = :now
					where id = :documentId and account_id = :accountId
					""")
				.param("filename", file.filename())
				.param("now", Timestamp.from(now))
				.param("documentId", documentId)
				.param("accountId", accountId)
				.update();
			touchBase(accountId, knowledgeBaseId, now);
			return new ReplaceResult(new UploadResult(documentId, knowledgeBaseId, versionId),
					previous.filename(), previous.status(), file.filename(),
					previous.activeVersionId() == null ? "PROCESSING" : "READY");
		});
		UploadResult upload = result.upload();
		if (!ingestion.schedule(upload.documentId(), upload.versionId())) {
			compensateRejectedReplace(accountId, upload, result.previousFilename(),
					result.previousStatus(), result.rejectedFilename(), result.rejectedStatus());
			throw ingestionBusy();
		}
		return document(accountId, knowledgeBaseId, upload.documentId());
	}

	public DocumentView retryIngestion(UUID accountId, UUID knowledgeBaseId, UUID documentId) {
		VersionState version = transaction.execute(status -> {
			lockActiveAccount(accountId);
			lockBase(accountId, knowledgeBaseId);
			lockDocument(accountId, knowledgeBaseId, documentId);
			VersionState latest = jdbc.sql("""
					select id, status
					from knowledge_document_version
					where document_id = :documentId
					order by version_number desc
					limit 1
					for update
					""")
				.param("documentId", documentId)
				.query((rs, row) -> new VersionState(rs.getObject("id", UUID.class),
						rs.getString("status")))
				.optional()
				.orElseThrow(KnowledgeApiException::notFound);
			if ("PROCESSING".equals(latest.status())) {
				throw KnowledgeApiException.limit("ingestion_in_progress",
						"The document is already being ingested.");
			}
			if (!"FAILED".equals(latest.status()) && !"UPLOADED".equals(latest.status())) {
				return latest;
			}
			Instant now = clock.instant();
			jdbc.sql("""
					update knowledge_document_version
					set status = 'UPLOADED', failure_code = null, updated_at = :now
					where id = :versionId and status in ('FAILED', 'UPLOADED')
					""")
				.param("now", Timestamp.from(now))
				.param("versionId", latest.versionId())
				.update();
			jdbc.sql("""
					update knowledge_document
					set status = case when active_version_id is null then 'PROCESSING' else 'READY' end,
						updated_at = :now
					where id = :documentId
					""")
				.param("now", Timestamp.from(now))
				.param("documentId", documentId)
				.update();
			return new VersionState(latest.versionId(), "UPLOADED");
		});
		if (!"FAILED".equals(version.status()) && !"UPLOADED".equals(version.status())) {
			return document(accountId, knowledgeBaseId, documentId);
		}
		if (!ingestion.schedule(documentId, version.versionId())) {
			throw KnowledgeApiException.limit("ingestion_busy",
					"Knowledge ingestion capacity is busy; retry later.");
		}
		return document(accountId, knowledgeBaseId, documentId);
	}

	public PageResult<DocumentView> documents(UUID accountId, UUID knowledgeBaseId, int page,
			int size) {
		validatePaging(page, size);
		requireBase(accountId, knowledgeBaseId);
		long total = jdbc.sql("""
				select count(*)
				from knowledge_document d
				where d.knowledge_base_id = :knowledgeBaseId and d.account_id = :accountId
					and exists (
						select 1 from knowledge_document_version v
						where v.document_id = d.id
					)
				""")
			.param("knowledgeBaseId", knowledgeBaseId)
			.param("accountId", accountId)
			.query(Long.class)
			.single();
		List<DocumentView> items = jdbc.sql("""
				select d.id, d.knowledge_base_id, d.filename, d.status, d.active_version_id,
					v.version_number, v.content_type, v.byte_size, v.content_sha256,
					v.status as version_status, v.failure_code,
					d.created_at, d.updated_at
				from knowledge_document d
				join lateral (
					select v.version_number, v.content_type, v.byte_size, v.content_sha256,
						v.status, v.failure_code
					from knowledge_document_version v
					where v.document_id = d.id
					order by v.version_number desc
					limit 1
				) v on true
				where d.knowledge_base_id = :knowledgeBaseId and d.account_id = :accountId
				order by d.created_at desc, d.id
				limit :limit offset :offset
				""")
			.param("knowledgeBaseId", knowledgeBaseId)
			.param("accountId", accountId)
			.param("limit", size)
			.param("offset", (long) page * size)
			.query((rs, row) -> documentView(rs))
			.list();
		return new PageResult<>(List.copyOf(items), total, page, size);
	}

	public DocumentView document(UUID accountId, UUID knowledgeBaseId, UUID documentId) {
		requireBase(accountId, knowledgeBaseId);
		return findDocument(accountId, knowledgeBaseId, documentId)
			.orElseThrow(KnowledgeApiException::notFound);
	}

	public KnowledgeSource source(UUID accountId, UUID knowledgeBaseId, UUID documentId) {
		requireBase(accountId, knowledgeBaseId);
		return jdbc.sql("""
				select v.content_bytes, d.filename
				from knowledge_document d
				join lateral (
					select v.content_bytes
					from knowledge_document_version v
					where v.document_id = d.id
					order by case when v.id = d.active_version_id then 0 else 1 end,
						v.version_number desc
					limit 1
				) v on true
				where d.id = :documentId
					and d.knowledge_base_id = :knowledgeBaseId
					and d.account_id = :accountId
				""")
			.param("documentId", documentId)
			.param("knowledgeBaseId", knowledgeBaseId)
			.param("accountId", accountId)
			.query((rs, row) -> new KnowledgeSource(rs.getBytes("content_bytes"),
					rs.getString("filename")))
			.optional()
			.orElseThrow(KnowledgeApiException::notFound);
	}

	public void deleteDocument(UUID accountId, UUID knowledgeBaseId, UUID documentId) {
		transaction.executeWithoutResult(status -> {
			lockActiveAccount(accountId);
			lockBase(accountId, knowledgeBaseId);
			Optional<UUID> existing = jdbc.sql("""
					select id from knowledge_document
					where id = :documentId
						and knowledge_base_id = :knowledgeBaseId
						and account_id = :accountId
					for update
					""")
				.param("documentId", documentId)
				.param("knowledgeBaseId", knowledgeBaseId)
				.param("accountId", accountId)
				.query(UUID.class)
				.optional();
			if (existing.isEmpty()) {
				throw KnowledgeApiException.notFound();
			}
			jdbc.sql("delete from knowledge_document where id = :documentId")
				.param("documentId", documentId)
				.update();
			touchBase(accountId, knowledgeBaseId, clock.instant());
		});
	}

	private void lockActiveAccount(UUID accountId) {
		boolean enabled = jdbc.sql("""
				select enabled from account where id = :accountId for update
				""")
			.param("accountId", accountId)
			.query(Boolean.class)
			.optional()
			.orElse(false);
		if (!enabled) {
			throw KnowledgeApiException.accountInactive();
		}
	}

	private void lockKnowledgeWrite() {
		jdbc.sql("select pg_advisory_xact_lock(:key)")
			.param("key", KnowledgeLimits.KNOWLEDGE_WRITE_LOCK_KEY)
			.query((rs, row) -> Boolean.TRUE)
			.single();
	}

	private long count(String sql, Object... arguments) {
		var spec = jdbc.sql(sql);
		for (int index = 0; index < arguments.length; index += 2) {
			spec = spec.param((String) arguments[index], arguments[index + 1]);
		}
		return spec.query(Long.class).single();
	}

	private long sum(String sql, Object... arguments) {
		return count(sql, arguments);
	}

	private BaseRow lockBase(UUID accountId, UUID knowledgeBaseId) {
		return jdbc.sql("""
				select id, created_at from knowledge_base
				where id = :id and account_id = :accountId
				for update
				""")
			.param("id", knowledgeBaseId)
			.param("accountId", accountId)
			.query((rs, row) -> new BaseRow(rs.getObject("id", UUID.class),
					rs.getTimestamp("created_at").toInstant()))
			.optional()
			.orElseThrow(KnowledgeApiException::notFound);
	}

	private DocumentHeader lockDocument(UUID accountId, UUID knowledgeBaseId, UUID documentId) {
		return jdbc.sql("""
				select id, filename, created_at
				from knowledge_document
				where id = :documentId
					and knowledge_base_id = :knowledgeBaseId
					and account_id = :accountId
				for update
				""")
			.param("documentId", documentId)
			.param("knowledgeBaseId", knowledgeBaseId)
			.param("accountId", accountId)
			.query((rs, row) -> new DocumentHeader(rs.getObject("id", UUID.class),
					rs.getString("filename"), rs.getTimestamp("created_at").toInstant()))
			.optional()
			.orElseThrow(KnowledgeApiException::notFound);
	}

	private void requireBase(UUID accountId, UUID knowledgeBaseId) {
		boolean exists = jdbc.sql("""
				select exists (
					select 1 from knowledge_base
					where id = :id and account_id = :accountId
				)
				""")
			.param("id", knowledgeBaseId)
			.param("accountId", accountId)
			.query(Boolean.class)
			.single();
		if (!exists) {
			throw KnowledgeApiException.notFound();
		}
	}

	private Optional<KnowledgeBaseView> findBase(UUID accountId, UUID knowledgeBaseId) {
		return jdbc.sql("""
				select kb.id, kb.name, kb.created_at, kb.updated_at,
					(select count(*) from knowledge_document d
						where d.knowledge_base_id = kb.id and d.account_id = kb.account_id)
						as document_count
				from knowledge_base kb
				where kb.id = :id and kb.account_id = :accountId
				""")
			.param("id", knowledgeBaseId)
			.param("accountId", accountId)
			.query((rs, row) -> new KnowledgeBaseView(rs.getObject("id", UUID.class),
					rs.getString("name"), rs.getLong("document_count"),
					rs.getTimestamp("created_at").toInstant(),
					rs.getTimestamp("updated_at").toInstant()))
			.optional();
	}

	private Optional<DocumentView> findDocument(UUID accountId, UUID knowledgeBaseId,
			UUID documentId) {
		return jdbc.sql("""
				select d.id, d.knowledge_base_id, d.filename, d.status, d.active_version_id,
					v.version_number, v.content_type, v.byte_size, v.content_sha256,
					v.status as version_status, v.failure_code,
					d.created_at, d.updated_at
				from knowledge_document d
				join lateral (
					select v.version_number, v.content_type, v.byte_size, v.content_sha256,
						v.status, v.failure_code
					from knowledge_document_version v
					where v.document_id = d.id
					order by v.version_number desc
					limit 1
				) v on true
				where d.id = :documentId
					and d.knowledge_base_id = :knowledgeBaseId
					and d.account_id = :accountId
				""")
			.param("documentId", documentId)
			.param("knowledgeBaseId", knowledgeBaseId)
			.param("accountId", accountId)
			.query((rs, row) -> documentView(rs))
			.optional();
	}

	private long documentCount(UUID accountId, UUID knowledgeBaseId) {
		return jdbc.sql("""
				select count(*) from knowledge_document
				where knowledge_base_id = :knowledgeBaseId and account_id = :accountId
				""")
			.param("knowledgeBaseId", knowledgeBaseId)
			.param("accountId", accountId)
			.query(Long.class)
			.single();
	}

	private void touchBase(UUID accountId, UUID knowledgeBaseId, Instant now) {
		jdbc.sql("""
				update knowledge_base set updated_at = :now
				where id = :id and account_id = :accountId
				""")
			.param("now", Timestamp.from(now))
			.param("id", knowledgeBaseId)
			.param("accountId", accountId)
			.update();
	}

	private void compensateRejectedUpload(UUID accountId, UUID knowledgeBaseId, UUID documentId,
			UUID versionId) {
		transaction.executeWithoutResult(status -> {
			lockActiveAccount(accountId);
			lockKnowledgeWrite();
			lockBase(accountId, knowledgeBaseId);
			lockDocument(accountId, knowledgeBaseId, documentId);
			int deleted = jdbc.sql("""
					delete from knowledge_document
					where id = :documentId and account_id = :accountId
						and active_version_id is null
						and exists (
							select 1 from knowledge_document_version v
							where v.id = :versionId and v.document_id = :documentId
								and v.status = 'FAILED'
								and v.failure_code = 'ingestion_busy'
						)
					""")
				.param("documentId", documentId)
				.param("accountId", accountId)
				.param("versionId", versionId)
				.update();
			if (deleted > 1) {
				throw new IllegalStateException("Rejected upload compensation deleted multiple documents");
			}
		});
	}

	private void compensateRejectedReplace(UUID accountId, UploadResult result,
			String previousFilename, String previousStatus, String rejectedFilename,
			String rejectedStatus) {
		transaction.executeWithoutResult(status -> {
			lockActiveAccount(accountId);
			lockKnowledgeWrite();
			lockBase(accountId, result.knowledgeBaseId());
			lockDocument(accountId, result.knowledgeBaseId(), result.documentId());
			CandidateState candidate = jdbc.sql("""
					select status, failure_code, version_number
					from knowledge_document_version
					where id = :versionId and document_id = :documentId
					for update
					""")
				.param("versionId", result.versionId())
				.param("documentId", result.documentId())
				.query((rs, row) -> new CandidateState(rs.getString("status"),
						rs.getString("failure_code"), rs.getInt("version_number")))
				.optional()
				.orElse(null);
			if (candidate == null || !"FAILED".equals(candidate.status())
					|| !"ingestion_busy".equals(candidate.failureCode())) {
				return;
			}
			boolean hasNewerVersion = jdbc.sql("""
					select exists (
						select 1 from knowledge_document_version
						where document_id = :documentId and version_number > :versionNumber
					)
					""")
				.param("documentId", result.documentId())
				.param("versionNumber", candidate.versionNumber())
				.query(Boolean.class)
				.single();
			jdbc.sql("""
					delete from knowledge_document_version
					where id = :versionId and document_id = :documentId
						and status = 'FAILED' and failure_code = 'ingestion_busy'
					""")
				.param("versionId", result.versionId())
				.param("documentId", result.documentId())
				.update();
			if (hasNewerVersion) {
				return;
			}
			jdbc.sql("""
					update knowledge_document
					set filename = :filename, status = :status, updated_at = :now
					where id = :documentId and account_id = :accountId
						and filename = :rejectedFilename and status = :rejectedStatus
					""")
				.param("filename", previousFilename)
				.param("status", previousStatus)
				.param("now", Timestamp.from(clock.instant()))
				.param("documentId", result.documentId())
				.param("accountId", accountId)
				.param("rejectedFilename", rejectedFilename)
				.param("rejectedStatus", rejectedStatus)
				.update();
		});
	}

	private static KnowledgeApiException ingestionBusy() {
		return KnowledgeApiException.limit("ingestion_busy",
				"Knowledge ingestion capacity is busy; retry later.");
	}

	private static DocumentView documentView(java.sql.ResultSet rs)
			throws java.sql.SQLException {
		return new DocumentView(rs.getObject("id", UUID.class),
				rs.getObject("knowledge_base_id", UUID.class), rs.getString("filename"),
				rs.getString("status"), rs.getObject("active_version_id", UUID.class),
				rs.getInt("version_number"), rs.getString("content_type"),
				rs.getInt("byte_size"), rs.getString("content_sha256"),
				rs.getString("version_status"), rs.getString("failure_code"),
				rs.getTimestamp("created_at").toInstant(),
				rs.getTimestamp("updated_at").toInstant());
	}

	private void validatePaging(int page, int size) {
		if (page < 0 || page > MAX_PAGE || size < 1 || size > MAX_PAGE_SIZE) {
			throw KnowledgeApiException.invalidPagination();
		}
	}

	private record BaseRow(UUID id, Instant createdAt) {
	}

	private record DocumentHeader(UUID id, String filename, Instant createdAt) {
	}

	private record UploadResult(UUID documentId, UUID knowledgeBaseId, UUID versionId) {
	}

	private record VersionState(UUID versionId, String status) {
	}

	private record DocumentState(String filename, String status, UUID activeVersionId) {
	}

	private record ReplaceResult(UploadResult upload, String previousFilename,
			String previousStatus, String rejectedFilename, String rejectedStatus) {
	}

	private record CandidateState(String status, String failureCode, int versionNumber) {
	}

}
