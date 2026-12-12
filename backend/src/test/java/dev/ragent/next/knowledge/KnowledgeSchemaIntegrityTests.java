package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

import dev.ragent.next.chat.PostgresTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

class KnowledgeSchemaIntegrityTests extends KnowledgeIntegrationTest {

	@Test
	void allowsNullUntilActivationAndRejectsCrossDocumentVersionReferences() throws Exception {
		UUID accountId = createAccount("knowledge-schema");
		UUID knowledgeBaseId = knowledge.create(accountId, "Schema library").id();
		DocumentView first = knowledge.upload(accountId, knowledgeBaseId, "first.txt",
				"first".getBytes(StandardCharsets.UTF_8));
		DocumentView second = knowledge.upload(accountId, knowledgeBaseId, "second.txt",
				"second".getBytes(StandardCharsets.UTF_8));
		assertThat(first.activeVersionId()).isNull();
		assertThat(second.activeVersionId()).isNull();
		UUID firstVersionId = jdbc.sql("""
				select id from knowledge_document_version
				where document_id = :documentId
				order by version_number desc limit 1
				""")
			.param("documentId", first.id())
			.query(UUID.class)
			.single();
		jdbc.sql("""
				update knowledge_document set active_version_id = :versionId where id = :documentId
				""")
			.param("versionId", firstVersionId)
			.param("documentId", first.id())
			.update();
		assertThat(jdbc.sql("select active_version_id from knowledge_document where id = :id")
			.param("id", first.id())
			.query(UUID.class)
			.single()).isEqualTo(firstVersionId);

		UUID nullVersionDocumentId = UUID.randomUUID();
		jdbc.sql("""
				insert into knowledge_document
					(id, knowledge_base_id, account_id, filename, status,
						active_version_id, created_at, updated_at)
				values (:id, :knowledgeBaseId, :accountId, 'pending.txt', 'UPLOADED',
					null, :now, :now)
				""")
			.param("id", nullVersionDocumentId)
			.param("knowledgeBaseId", knowledgeBaseId)
			.param("accountId", accountId)
			.param("now", Timestamp.from(Instant.now()))
			.update();
		assertThat(jdbc.sql("select active_version_id from knowledge_document where id = :id")
			.param("id", nullVersionDocumentId)
			.query(UUID.class)
			.optional()).isEmpty();

		try (var connection = DriverManager.getConnection(PostgresTestSupport.jdbcUrl(),
				PostgresTestSupport.username(), PostgresTestSupport.password())) {
			connection.setAutoCommit(false);
			try (var statement = connection.prepareStatement("""
					update knowledge_document set active_version_id = ? where id = ?
					""")) {
				statement.setObject(1, firstVersionId);
				statement.setObject(2, second.id());
				assertThat(statement.executeUpdate()).isEqualTo(1);
			}
			assertThatThrownBy(connection::commit)
				.isInstanceOf(SQLException.class)
				.hasMessageContaining("knowledge_document_active_version_fk");
			connection.rollback();
		}
		assertThat(jdbc.sql("select active_version_id from knowledge_document where id = :id")
			.param("id", second.id())
			.query((rs, row) -> rs.getObject("active_version_id", UUID.class))
			.optional()).isEmpty();

		knowledge.deleteDocument(accountId, knowledgeBaseId, second.id());
		assertThat(jdbc.sql("select count(*) from knowledge_document_version where document_id = :id")
			.param("id", second.id())
			.query(Long.class)
			.single()).isZero();

		knowledge.delete(accountId, knowledgeBaseId);
		assertThat(jdbc.sql("select count(*) from knowledge_document").query(Long.class).single())
			.isZero();
		assertThat(jdbc.sql("select count(*) from knowledge_document_version")
			.query(Long.class)
			.single()).isZero();
	}

	@Test
	void enforcesTheTenVersionDatabaseBound() {
		UUID accountId = createAccount("knowledge-version-bound");
		UUID knowledgeBaseId = knowledge.create(accountId, "Version bound").id();
		DocumentView document = knowledge.upload(accountId, knowledgeBaseId, "bounded.txt",
				"v".getBytes(StandardCharsets.UTF_8));
		byte[] content = "v".getBytes(StandardCharsets.UTF_8);
		String sha = sha256(content);
		for (int version = 2; version <= 10; version++) {
			insertVersion(document.id(), version, content, sha);
		}
		assertThatThrownBy(() -> insertVersion(document.id(), 11, content, sha))
			.isInstanceOf(DataAccessException.class)
			.hasMessageContaining("knowledge_document_version_number_bounded");
	}

	private void insertVersion(UUID documentId, int versionNumber, byte[] content, String sha) {
		jdbc.sql("""
				insert into knowledge_document_version
					(id, document_id, version_number, content_type, byte_size,
						content_sha256, content_bytes, content_text, status, created_at)
				values (:id, :documentId, :versionNumber, 'text/plain', :byteSize,
					:sha, :bytes, 'v', 'UPLOADED', :now)
				""")
			.param("id", UUID.randomUUID())
			.param("documentId", documentId)
			.param("versionNumber", versionNumber)
			.param("byteSize", content.length)
			.param("sha", sha)
			.param("bytes", content)
			.param("now", Timestamp.from(Instant.now()))
			.update();
	}

	private static String sha256(byte[] content) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
		}
		catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException("SHA-256 is not available", exception);
		}
	}

}
