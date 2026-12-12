package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import dev.ragent.next.chat.PostgresTestSupport;
import org.junit.jupiter.api.Test;

class KnowledgeSchemaIntegrityTests extends KnowledgeIntegrationTest {

	@Test
	void allowsNullUntilActivationAndRejectsCrossDocumentVersionReferences() throws Exception {
		UUID accountId = createAccount("knowledge-schema");
		UUID knowledgeBaseId = knowledge.create(accountId, "Schema library").id();
		DocumentView first = knowledge.upload(accountId, knowledgeBaseId, "first.txt",
				"first".getBytes(StandardCharsets.UTF_8));
		DocumentView second = knowledge.upload(accountId, knowledgeBaseId, "second.txt",
				"second".getBytes(StandardCharsets.UTF_8));
		assertThat(first.activeVersionId()).isNotNull();
		assertThat(second.activeVersionId()).isNotNull();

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
				statement.setObject(1, first.activeVersionId());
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
			.query(UUID.class)
			.single()).isEqualTo(second.activeVersionId());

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

}
