package dev.ragent.next.application;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class RestoreVerificationService {

	private static final String TRIGGER_NAME = "live_grant_revocation_guard";
	private static final String FUNCTION_NAME = "ragent_guard_live_grant_revocation";
	private static final String CONSTRAINT_NAME = "live_grant_revocation_fact";
	private static final int EXPECTED_TRIGGER_TYPE = 23;
	private static final String EXPECTED_VECTOR_VERSION = "1.0.0";
	private static final String EXPECTED_TRIGGER_DEFINITION =
			"CREATE TRIGGER live_grant_revocation_guard BEFORE INSERT OR UPDATE ON live_grant "
					+ "FOR EACH ROW EXECUTE FUNCTION ragent_guard_live_grant_revocation()";
	private static final String EXPECTED_FUNCTION_DEFINITION = normalizeWhitespace("""
			CREATE OR REPLACE FUNCTION public.ragent_guard_live_grant_revocation()
			 RETURNS trigger
			 LANGUAGE plpgsql
			AS $function$
			begin
			    if tg_op = 'UPDATE'
			            and (old.state = 'REVOKED' or old.revoked_at is not null) then
			        raise exception 'A revoked live grant is terminal and cannot be updated'
			            using errcode = '23514';
			    end if;

			    if new.state = 'REVOKED' then
			        new.revoked_at := coalesce(new.revoked_at, clock_timestamp());
			    elsif new.revoked_at is not null then
			        raise exception 'revoked_at requires the REVOKED grant state'
			            using errcode = '23514';
			    end if;

			    return new;
			end;
			$function$
			""");
	private static final String EXPECTED_CONSTRAINT_DEFINITION =
			"CHECK ((state::text = 'REVOKED'::text) = (revoked_at IS NOT NULL))";

	private static final Set<String> LIVE_GRANT_COLUMNS = Set.of(
			"id", "grant_key", "environment", "provider", "model", "data_policy", "state",
			"valid_from", "expires_at", "max_calls", "max_input_tokens_per_call",
			"max_output_tokens_per_call", "max_cost_usd", "input_usd_per_token",
			"output_usd_per_token", "deadline_ms", "budget_scope", "rate_source",
			"rate_verified_on", "cache_hit_input_usd_per_token",
			"cache_miss_input_usd_per_token", "state_reason", "revoked_at",
			"rag_allowed");

	private static final Set<String> PRODUCT_GUARD_COLUMNS = Set.of(
			"id", "state", "state_reason", "review_note", "reviewed_at", "updated_at");

	private final DataSource dataSource;
	private final JdbcClient jdbc;

	public RestoreVerificationService(DataSource dataSource, JdbcClient jdbc) {
		this.dataSource = dataSource;
		this.jdbc = jdbc;
	}

	public String verifyCurrent() {
		try {
			Flyway.configure()
				.dataSource(dataSource)
				.locations("classpath:db/migration")
				.load()
				.validate();
		}
		catch (FlywayException exception) {
			throw new IllegalStateException(
					"Restored database failed Flyway validation or checksum verification",
					exception);
		}

		String version = jdbc.sql("""
				select version
				from flyway_schema_history
				where success
				order by installed_rank desc
				limit 1
				""")
			.query(String.class)
			.optional()
			.orElseThrow(() -> new IllegalStateException(
					"Restored database has no successful Flyway migration history"));
		if (!"8".equals(version)) {
			throw new IllegalStateException(
					"Restored database Flyway version must be 8, but was " + version);
		}
		long failed = jdbc.sql("""
				select count(*) from flyway_schema_history where success = false
				""")
			.query(Long.class)
			.single();
		if (failed != 0) {
			throw new IllegalStateException("Restored database contains failed migrations");
		}
		requireTable("product_budget_guard");
		requireTable("live_grant");
		requireColumns("live_grant", LIVE_GRANT_COLUMNS);
		requireColumns("product_budget_guard", PRODUCT_GUARD_COLUMNS);
		verifyKnowledgeFoundation();
		verifyRagChatStructure();
		verifyVectorExtension();
		verifyRevocationMetadata();

		String guardState = jdbc.sql("""
				select state from product_budget_guard where id = 1
				""")
			.query(String.class)
			.optional()
			.orElseThrow(() -> new IllegalStateException(
					"Restored database product budget guard is missing"));
		if (!"FROZEN".equals(guardState)) {
			throw new IllegalStateException(
					"Restored database product budget guard is not FROZEN");
		}
		long activeGrants = jdbc.sql("""
				select count(*)
				from live_grant
				where environment = 'PRODUCT' and state = 'ACTIVE'
				""")
			.query(Long.class)
			.single();
		if (activeGrants != 0) {
			throw new IllegalStateException(
					"Restored database still contains an ACTIVE PRODUCT grant");
		}
		verifyRevocationBehavior();
		return "restoreValidation=PASS flywayVersion=8 checksum=PASS "
				+ "productGuard=FROZEN activeProductGrants=0 "
				+ "knowledgeFoundation=PASS knowledgeConstraints=SEMANTIC_PASS "
				+ "knowledgeIngestion=PASS chunkVectors=PASS "
				+ "knowledgeIndexes=PASS vectorExtension=1.0.0 EXACT_PASS "
				+ "ragChat=PASS "
				+ "revokedAt=PRESENT revocationTrigger=SEMANTIC_PASS "
				+ "revocationConstraint=SEMANTIC_PASS revocationProbe=ROLLED_BACK";
	}

	private void verifyRagChatStructure() {
		requireColumns("conversation", Set.of("purpose", "knowledge_base_id"));
		requireTable("chat_turn_citation");
		requireColumns("chat_turn_citation",
				Set.of("turn_id", "citation_index", "document_id", "version_id", "chunk_id",
						"filename", "start_offset", "end_offset"));
		requireRagColumn("conversation", "purpose", "character varying", false);
		requireRagColumn("conversation", "knowledge_base_id", "uuid", true);
		requireRagColumn("live_grant", "rag_allowed", "boolean", false);
		requireRagDefault("live_grant", "rag_allowed", "false", "'false'::boolean");
		requireRagColumn("chat_turn_citation", "turn_id", "bigint", false);
		requireRagColumn("chat_turn_citation", "citation_index", "integer", false);
		requireRagColumn("chat_turn_citation", "document_id", "uuid", false);
		requireRagColumn("chat_turn_citation", "version_id", "uuid", false);
		requireRagColumn("chat_turn_citation", "chunk_id", "uuid", false);
		requireRagColumn("chat_turn_citation", "filename", "character varying", false);
		requireRagColumn("chat_turn_citation", "start_offset", "integer", false);
		requireRagColumn("chat_turn_citation", "end_offset", "integer", false);
		requireRagColumnAbsent("chat_turn_citation", "evidence_text");
		requireRagConstraint("conversation", "conversation_purpose_valid", "c",
				"CHECK (purpose::text = ANY (ARRAY['CHAT'::character varying, 'RAG'::character varying]::text[]))",
				"CHECK (purpose::text = ANY (ARRAY['CHAT'::character varying::text, 'RAG'::character varying::text]))");
		requireRagConstraint("conversation", "conversation_purpose_binding", "c",
				"CHECK (purpose::text = 'CHAT'::text AND knowledge_base_id IS NULL OR purpose::text = 'RAG'::text)");
		requireRagConstraint("conversation", "conversation_knowledge_owner_fk", "f",
				"FOREIGN KEY (knowledge_base_id, account_id) REFERENCES knowledge_base(id, account_id) ON DELETE SET NULL (knowledge_base_id)");
		requireRagConstraint("chat_turn_citation", "chat_turn_citation_pkey", "p",
				"PRIMARY KEY (turn_id, citation_index)");
		requireRagConstraint("chat_turn_citation", "chat_turn_citation_turn_id_fkey", "f",
				"FOREIGN KEY (turn_id) REFERENCES chat_turn(id) ON DELETE CASCADE");
		requireRagConstraint("chat_turn_citation", "chat_turn_citation_index_bounded", "c",
				"CHECK (citation_index >= 1 AND citation_index <= 5)");
		requireRagConstraint("chat_turn_citation", "chat_turn_citation_offsets_valid", "c",
				"CHECK (start_offset >= 0 AND end_offset > start_offset)");
		requireRagIndex("conversation_knowledge_base_idx",
				"CREATE INDEX conversation_knowledge_base_idx ON public.conversation USING btree (knowledge_base_id) WHERE (knowledge_base_id IS NOT NULL)");
		requireRagIndex("chat_turn_citation_document_idx",
				"CREATE INDEX chat_turn_citation_document_idx ON public.chat_turn_citation USING btree (document_id)");
	}

	private void verifyKnowledgeFoundation() {
		requireTable("knowledge_base");
		requireTable("knowledge_document");
		requireTable("knowledge_document_version");
		requireTable("knowledge_chunk");
		requireColumns("knowledge_base",
				Set.of("id", "account_id", "name", "created_at", "updated_at"));
		requireColumns("knowledge_document",
				Set.of("id", "knowledge_base_id", "account_id", "filename", "status",
						"active_version_id", "created_at", "updated_at"));
		requireColumns("knowledge_document_version",
				Set.of("id", "document_id", "version_number", "content_type", "byte_size",
						"content_sha256", "content_bytes", "content_text", "status",
						"embedding_provider", "embedding_model", "embedding_model_digest",
						"embedding_dimension", "embedding_input_strategy", "chunk_count",
						"failure_code", "created_at", "updated_at"));
		requireColumns("knowledge_chunk",
				Set.of("id", "version_id", "chunk_index", "content_text", "start_offset",
						"end_offset", "embedding", "created_at"));

		requireConstraint("knowledge_base", "knowledge_base_pkey", "p",
				"PRIMARY KEY (id)");
		requireConstraint("knowledge_base", "knowledge_base_account_id_fkey", "f",
				"FOREIGN KEY (account_id) REFERENCES account(id)");
		requireConstraint("knowledge_base", "knowledge_base_id_account_unique", "u",
				"UNIQUE (id, account_id)");
		requireConstraint("knowledge_base", "knowledge_base_name_not_blank", "c",
				"CHECK (btrim(name::text) <> ''::text)");

		requireConstraint("knowledge_document", "knowledge_document_pkey", "p",
				"PRIMARY KEY (id)");
		requireConstraint("knowledge_document", "knowledge_document_kb_owner_fk", "f",
				"FOREIGN KEY (knowledge_base_id, account_id) REFERENCES knowledge_base(id, account_id) ON DELETE CASCADE");
		requireConstraint("knowledge_document", "knowledge_document_id_account_unique", "u",
				"UNIQUE (id, account_id)");
		requireConstraint("knowledge_document", "knowledge_document_status_valid", "c",
				"CHECK (status::text = ANY (ARRAY['UPLOADED'::character varying, 'PROCESSING'::character varying, 'READY'::character varying, 'FAILED'::character varying]::text[]))",
				"CHECK (status::text = ANY (ARRAY['UPLOADED'::character varying::text, 'PROCESSING'::character varying::text, 'READY'::character varying::text, 'FAILED'::character varying::text]))");
		requireConstraint("knowledge_document", "knowledge_document_ready_has_active_version", "c",
				"CHECK (status::text <> 'READY'::text OR active_version_id IS NOT NULL)");
		requireConstraint("knowledge_document", "knowledge_document_active_status", "c",
				"CHECK (active_version_id IS NULL OR status::text = 'READY'::text)");
		requireConstraint("knowledge_document", "knowledge_document_filename_not_blank", "c",
				"CHECK (btrim(filename::text) <> ''::text)");
		requireConstraint("knowledge_document", "knowledge_document_active_version_fk", "f",
				"FOREIGN KEY (active_version_id, id) REFERENCES knowledge_document_version(id, document_id) DEFERRABLE INITIALLY DEFERRED");

		requireConstraint("knowledge_document_version", "knowledge_document_version_pkey", "p",
				"PRIMARY KEY (id)");
		requireConstraint("knowledge_document_version",
				"knowledge_document_version_document_id_fkey", "f",
				"FOREIGN KEY (document_id) REFERENCES knowledge_document(id) ON DELETE CASCADE");
		requireConstraint("knowledge_document_version",
				"knowledge_document_version_number_bounded", "c",
				"CHECK (version_number >= 1 AND version_number <= 10)");
		requireConstraint("knowledge_document_version",
				"knowledge_document_version_content_type_valid", "c",
				"CHECK (content_type::text = ANY (ARRAY['text/plain'::character varying, 'text/markdown'::character varying]::text[]))",
				"CHECK (content_type::text = ANY (ARRAY['text/plain'::character varying::text, 'text/markdown'::character varying::text]))");
		requireConstraint("knowledge_document_version",
				"knowledge_document_version_byte_size_bounded", "c",
				"CHECK (byte_size >= 1 AND byte_size <= 65536)");
		requireConstraint("knowledge_document_version",
				"knowledge_document_version_byte_length", "c",
				"CHECK (octet_length(content_bytes) = byte_size)");
		requireConstraint("knowledge_document_version",
				"knowledge_document_version_sha256_hex", "c",
				"CHECK (content_sha256::text ~ '^[0-9a-f]{64}$'::text)");
		requireConstraint("knowledge_document_version",
				"knowledge_document_version_status_valid", "c",
				"CHECK (status::text = ANY (ARRAY['UPLOADED'::character varying, 'PROCESSING'::character varying, 'READY'::character varying, 'FAILED'::character varying]::text[]))",
				"CHECK (status::text = ANY (ARRAY['UPLOADED'::character varying::text, 'PROCESSING'::character varying::text, 'READY'::character varying::text, 'FAILED'::character varying::text]))");
		requireConstraint("knowledge_document_version",
				"knowledge_document_version_failure", "c",
				"CHECK (status::text = 'FAILED'::text AND failure_code IS NOT NULL AND btrim(failure_code::text) <> ''::text OR status::text <> 'FAILED'::text AND failure_code IS NULL)");
		requireConstraint("knowledge_document_version",
				"knowledge_document_version_ready_metadata", "c",
				"CHECK (status::text <> 'READY'::text OR embedding_provider IS NOT NULL AND embedding_model IS NOT NULL AND embedding_model_digest IS NOT NULL AND embedding_dimension = 1024 AND embedding_input_strategy IS NOT NULL AND chunk_count >= 1 AND chunk_count <= 256)");
		requireConstraint("knowledge_document_version",
				"knowledge_document_version_chunk_count_bounded", "c",
				"CHECK (chunk_count >= 0 AND chunk_count <= 256)");
		requireConstraint("knowledge_document_version",
				"knowledge_document_version_document_number_unique", "u",
				"UNIQUE (document_id, version_number)");
		requireConstraint("knowledge_document_version",
				"knowledge_document_version_id_document_unique", "u",
				"UNIQUE (id, document_id)");

		requireConstraint("knowledge_chunk", "knowledge_chunk_pkey", "p",
				"PRIMARY KEY (id)");
		requireConstraint("knowledge_chunk", "knowledge_chunk_version_id_fkey", "f",
				"FOREIGN KEY (version_id) REFERENCES knowledge_document_version(id) ON DELETE CASCADE");
		requireConstraint("knowledge_chunk", "knowledge_chunk_index_bounded", "c",
				"CHECK (chunk_index >= 0 AND chunk_index <= 255)");
		requireConstraint("knowledge_chunk", "knowledge_chunk_text_not_blank", "c",
				"CHECK (btrim(content_text) <> ''::text)");
		requireConstraint("knowledge_chunk", "knowledge_chunk_offsets_valid", "c",
				"CHECK (start_offset >= 0 AND end_offset > start_offset)");
		requireConstraint("knowledge_chunk", "knowledge_chunk_embedding_dimension", "c",
				"CHECK (vector_dims(embedding) = 1024)");
		requireConstraint("knowledge_chunk", "knowledge_chunk_version_index_unique", "u",
				"UNIQUE (version_id, chunk_index)");

		requireIndex("knowledge_base_account_updated_idx",
				"CREATE INDEX knowledge_base_account_updated_idx ON public.knowledge_base USING btree (account_id, updated_at DESC)");
		requireIndex("knowledge_document_kb_created_idx",
				"CREATE INDEX knowledge_document_kb_created_idx ON public.knowledge_document USING btree (knowledge_base_id, created_at DESC, id)");
		requireIndex("knowledge_document_account_idx",
				"CREATE INDEX knowledge_document_account_idx ON public.knowledge_document USING btree (account_id)");
		requireIndex("knowledge_document_version_document_idx",
				"CREATE INDEX knowledge_document_version_document_idx ON public.knowledge_document_version USING btree (document_id, version_number DESC)");
		requireIndex("knowledge_chunk_version_index_idx",
				"CREATE INDEX knowledge_chunk_version_index_idx ON public.knowledge_chunk USING btree (version_id, chunk_index)");

		requireColumn("knowledge_base", "id", "uuid", false);
		requireColumn("knowledge_base", "account_id", "uuid", false);
		requireColumn("knowledge_base", "name", "character varying", false);
		requireColumn("knowledge_base", "created_at", "timestamp with time zone", false);
		requireColumn("knowledge_base", "updated_at", "timestamp with time zone", false);
		requireColumn("knowledge_document", "id", "uuid", false);
		requireColumn("knowledge_document", "knowledge_base_id", "uuid", false);
		requireColumn("knowledge_document", "account_id", "uuid", false);
		requireColumn("knowledge_document", "filename", "character varying", false);
		requireColumn("knowledge_document", "status", "character varying", false);
		requireColumn("knowledge_document", "active_version_id", "uuid", true);
		requireColumn("knowledge_document", "created_at", "timestamp with time zone", false);
		requireColumn("knowledge_document", "updated_at", "timestamp with time zone", false);
		requireColumn("knowledge_document_version", "id", "uuid", false);
		requireColumn("knowledge_document_version", "document_id", "uuid", false);
		requireColumn("knowledge_document_version", "version_number", "integer", false);
		requireColumn("knowledge_document_version", "content_type", "character varying", false);
		requireColumn("knowledge_document_version", "byte_size", "integer", false);
		requireColumn("knowledge_document_version", "content_sha256", "character varying", false);
		requireColumn("knowledge_document_version", "content_bytes", "bytea", false);
		requireColumn("knowledge_document_version", "content_text", "text", false);
		requireColumn("knowledge_document_version", "status", "character varying", false);
		requireColumn("knowledge_document_version", "embedding_provider",
				"character varying", true);
		requireColumn("knowledge_document_version", "embedding_model",
				"character varying", true);
		requireColumn("knowledge_document_version", "embedding_model_digest",
				"character varying", true);
		requireColumn("knowledge_document_version", "embedding_dimension", "integer", true);
		requireColumn("knowledge_document_version", "embedding_input_strategy",
				"character varying", true);
		requireColumn("knowledge_document_version", "chunk_count", "integer", false);
		requireColumn("knowledge_document_version", "failure_code",
				"character varying", true);
		requireColumn("knowledge_document_version", "created_at", "timestamp with time zone", false);
		requireColumn("knowledge_document_version", "updated_at",
				"timestamp with time zone", false);
		requireColumn("knowledge_chunk", "id", "uuid", false);
		requireColumn("knowledge_chunk", "version_id", "uuid", false);
		requireColumn("knowledge_chunk", "chunk_index", "integer", false);
		requireColumn("knowledge_chunk", "content_text", "text", false);
		requireColumn("knowledge_chunk", "start_offset", "integer", false);
		requireColumn("knowledge_chunk", "end_offset", "integer", false);
		requireColumn("knowledge_chunk", "embedding", "USER-DEFINED", false);
		requireColumn("knowledge_chunk", "created_at", "timestamp with time zone", false);
		verifyKnowledgeVersionImmutability();
	}

	private void verifyKnowledgeVersionImmutability() {
		TriggerMetadata trigger = jdbc.sql("""
				select t.tgenabled,
					t.tgisinternal,
					t.tgtype,
					tn.nspname as table_schema,
					tc.relname as table_name,
					pn.nspname as function_schema,
					p.proname as function_name,
					p.prorettype::regtype::text as return_type,
					l.lanname as language,
					pg_get_triggerdef(t.oid, true) as trigger_definition,
					pg_get_functiondef(p.oid) as function_definition
				from pg_trigger t
				join pg_class tc on tc.oid = t.tgrelid
				join pg_namespace tn on tn.oid = tc.relnamespace
				join pg_proc p on p.oid = t.tgfoid
				join pg_namespace pn on pn.oid = p.pronamespace
				join pg_language l on l.oid = p.prolang
				where tn.nspname = 'public'
					and tc.relname = 'knowledge_document_version'
					and t.tgname = 'knowledge_version_content_immutable'
					and not t.tgisinternal
				""")
			.query((rs, row) -> new TriggerMetadata(
					rs.getString("tgenabled"),
					rs.getBoolean("tgisinternal"),
					rs.getInt("tgtype"),
					rs.getString("table_schema"),
					rs.getString("table_name"),
					rs.getString("function_schema"),
					rs.getString("function_name"),
					rs.getString("return_type"),
					rs.getString("language"),
					rs.getString("trigger_definition"),
					rs.getString("function_definition")))
			.optional()
			.orElseThrow(() -> new IllegalStateException(
					"Restored database is missing the Knowledge immutability trigger"));
		if (!"O".equals(trigger.enabled()) || trigger.internal()
				|| !"public".equals(trigger.tableSchema())
				|| !"knowledge_document_version".equals(trigger.tableName())
				|| !"public".equals(trigger.functionSchema())
				|| !"ragent_guard_knowledge_version_content".equals(trigger.functionName())
				|| !"trigger".equals(trigger.returnType())
				|| !"plpgsql".equals(trigger.language())
				|| !"CREATE TRIGGER knowledge_version_content_immutable BEFORE UPDATE ON knowledge_document_version FOR EACH ROW EXECUTE FUNCTION ragent_guard_knowledge_version_content()"
					.equals(normalizeWhitespace(trigger.definition()))
				|| !normalizeWhitespace(trigger.functionDefinition())
					.contains("Knowledge version content is immutable")) {
			throw new IllegalStateException(
					"Restored Knowledge immutability trigger is invalid");
		}
		verifyKnowledgeImmutabilityBehavior();
	}

	private void verifyKnowledgeImmutabilityBehavior() {
		UUID accountId = UUID.randomUUID();
		UUID knowledgeBaseId = UUID.randomUUID();
		UUID documentId = UUID.randomUUID();
		UUID versionId = UUID.randomUUID();
		Timestamp now = Timestamp.from(Instant.now());
		try (Connection connection = dataSource.getConnection()) {
			boolean previousAutoCommit = connection.getAutoCommit();
			connection.setAutoCommit(false);
			try {
				try (PreparedStatement statement = connection.prepareStatement("""
						insert into account
							(id, username, password_hash, enabled, session_version, created_at, updated_at)
						values (?, ?, 'synthetic', true, 0, ?, ?)
						""")) {
					statement.setObject(1, accountId);
					statement.setString(2, "restore-immutability-" + accountId);
					statement.setTimestamp(3, now);
					statement.setTimestamp(4, now);
					statement.executeUpdate();
				}
				try (PreparedStatement statement = connection.prepareStatement("""
						insert into knowledge_base (id, account_id, name, created_at, updated_at)
						values (?, ?, 'Synthetic restore probe', ?, ?)
						""")) {
					statement.setObject(1, knowledgeBaseId);
					statement.setObject(2, accountId);
					statement.setTimestamp(3, now);
					statement.setTimestamp(4, now);
					statement.executeUpdate();
				}
				try (PreparedStatement statement = connection.prepareStatement("""
						insert into knowledge_document
							(id, knowledge_base_id, account_id, filename, status,
								active_version_id, created_at, updated_at)
						values (?, ?, ?, 'restore-probe.txt', 'UPLOADED', null, ?, ?)
						""")) {
					statement.setObject(1, documentId);
					statement.setObject(2, knowledgeBaseId);
					statement.setObject(3, accountId);
					statement.setTimestamp(4, now);
					statement.setTimestamp(5, now);
					statement.executeUpdate();
				}
				try (PreparedStatement statement = connection.prepareStatement("""
						insert into knowledge_document_version
							(id, document_id, version_number, content_type, byte_size,
								content_sha256, content_bytes, content_text, status,
								created_at, updated_at)
						values (?, ?, 1, 'text/plain', 5, repeat('a', 64), ?, 'probe',
							'UPLOADED', ?, ?)
						""")) {
					statement.setObject(1, versionId);
					statement.setObject(2, documentId);
					statement.setBytes(3, "probe".getBytes(StandardCharsets.UTF_8));
					statement.setTimestamp(4, now);
					statement.setTimestamp(5, now);
					statement.executeUpdate();
				}
				SQLException rejected = null;
				try (PreparedStatement statement = connection.prepareStatement("""
						update knowledge_document_version
						set content_text = 'changed' where id = ?
						""")) {
					statement.setObject(1, versionId);
					statement.executeUpdate();
				}
				catch (SQLException exception) {
					rejected = exception;
				}
				if (rejected == null || !"23514".equals(rejected.getSQLState())
						|| !rejected.getMessage().contains(
								"Knowledge version content is immutable")) {
					throw new IllegalStateException(
							"Restored Knowledge immutability trigger did not reject content mutation",
							rejected);
				}
				connection.rollback();
			}
			catch (SQLException | RuntimeException exception) {
				connection.rollback();
				throw exception;
			}
			finally {
				connection.setAutoCommit(previousAutoCommit);
			}
		}
		catch (SQLException exception) {
			throw new IllegalStateException(
					"Restored database failed the Knowledge immutability behavior probe", exception);
		}
	}

	private void requireConstraint(String table, String name, String type,
			String... expectedDefinitions) {
		requireConstraintForArea("Knowledge", table, name, type, expectedDefinitions);
	}

	private void requireRagConstraint(String table, String name, String type,
			String... expectedDefinitions) {
		requireConstraintForArea("RAG", table, name, type, expectedDefinitions);
	}

	private void requireConstraintForArea(String area, String table, String name, String type,
			String... expectedDefinitions) {
		ConstraintRow constraint = jdbc.sql("""
				select c.contype, c.convalidated,
					pg_get_constraintdef(c.oid, true) as definition
				from pg_constraint c
				join pg_class t on t.oid = c.conrelid
				join pg_namespace n on n.oid = t.relnamespace
				where n.nspname = 'public' and t.relname = :table and c.conname = :name
				""")
			.param("table", table)
			.param("name", name)
			.query((rs, row) -> new ConstraintRow(rs.getString("contype"),
					rs.getBoolean("convalidated"), rs.getString("definition")))
			.optional()
			.orElseThrow(() -> new IllegalStateException(
					"Restored database is missing " + area + " constraint: " + table + "." + name));
		String definition = normalizeWhitespace(constraint.definition());
		boolean definitionMatches = false;
		for (String expectedDefinition : expectedDefinitions) {
			if (normalizeWhitespace(expectedDefinition).equals(definition)) {
				definitionMatches = true;
				break;
			}
		}
		if (!type.equals(constraint.type()) || !constraint.validated() || !definitionMatches) {
			throw new IllegalStateException(
					"Restored database has an invalid " + area + " constraint: " + table + "." + name);
		}
	}

	private void requireIndex(String name, String expectedDefinition) {
		requireIndexForArea("Knowledge", name, expectedDefinition);
	}

	private void requireRagIndex(String name, String expectedDefinition) {
		requireIndexForArea("RAG", name, expectedDefinition);
	}

	private void requireIndexForArea(String area, String name, String expectedDefinition) {
		IndexRow index = jdbc.sql("""
				select i.indisvalid, i.indisready, pg_get_indexdef(i.indexrelid) as definition
				from pg_index i
				join pg_class idx on idx.oid = i.indexrelid
				join pg_namespace n on n.oid = idx.relnamespace
				where n.nspname = 'public' and idx.relname = :name
				""")
			.param("name", name)
			.query((rs, row) -> new IndexRow(rs.getBoolean("indisvalid"),
					rs.getBoolean("indisready"), rs.getString("definition")))
			.optional()
			.orElseThrow(() -> new IllegalStateException(
					"Restored database is missing " + area + " index: " + name));
		if (!index.valid() || !index.ready()
				|| !normalizeWhitespace(expectedDefinition)
					.equals(normalizeWhitespace(index.definition()))) {
			throw new IllegalStateException(
					"Restored database has an invalid " + area + " index: " + name);
		}
	}

	private void requireColumn(String table, String column, String dataType, boolean nullable) {
		requireColumnForArea("Knowledge", table, column, dataType, nullable);
	}

	private void requireRagDefault(String table, String column, String... expectedDefaults) {
		String actual = jdbc.sql("""
				select coalesce(column_default, '')
				from information_schema.columns
				where table_schema = 'public' and table_name = :table and column_name = :column
				""")
			.param("table", table)
			.param("column", column)
			.query(String.class)
			.optional()
			.orElseThrow(() -> new IllegalStateException(
					"Restored database is missing RAG column: " + table + "." + column));
		if (java.util.Arrays.stream(expectedDefaults)
			.noneMatch(expected -> expected.equals(actual.strip()))) {
			throw new IllegalStateException(
					"Restored database has an invalid RAG default: " + table + "." + column);
		}
	}

	private void requireRagColumnAbsent(String table, String column) {
		boolean exists = jdbc.sql("""
				select exists (
					select 1 from information_schema.columns
					where table_schema = 'public' and table_name = :table and column_name = :column
				)
				""")
			.param("table", table)
			.param("column", column)
			.query(Boolean.class)
			.single();
		if (exists) {
			throw new IllegalStateException(
					"Restored database contains forbidden RAG column: " + table + "." + column);
		}
	}

	private void requireRagColumn(String table, String column, String dataType, boolean nullable) {
		requireColumnForArea("RAG", table, column, dataType, nullable);
	}

	private void requireColumnForArea(String area, String table, String column, String dataType,
			boolean nullable) {
		ColumnRow actual = jdbc.sql("""
				select data_type, is_nullable
				from information_schema.columns
				where table_schema = 'public' and table_name = :table and column_name = :column
				""")
			.param("table", table)
			.param("column", column)
			.query((rs, row) -> new ColumnRow(rs.getString("data_type"),
					rs.getString("is_nullable")))
			.optional()
			.orElseThrow(() -> new IllegalStateException(
					"Restored database is missing " + area + " column: " + table + "." + column));
		boolean actualNullable = "YES".equals(actual.nullable());
		if (!dataType.equals(actual.dataType()) || actualNullable != nullable) {
			throw new IllegalStateException(
					"Restored database has an invalid " + area + " column: " + table + "." + column);
		}
	}

	private void verifyVectorExtension() {
		String version = jdbc.sql("""
				select extversion from pg_extension where extname = 'vector'
				""")
			.query(String.class)
			.optional()
			.orElseThrow(() -> new IllegalStateException(
					"Restored database is missing the pgvector extension"));
		if (!EXPECTED_VECTOR_VERSION.equals(version)) {
			throw new IllegalStateException(
					"Restored database pgvector extension version must be "
							+ EXPECTED_VECTOR_VERSION + ", but was " + version);
		}
		Double distance = jdbc.sql("""
				select '[1,2,3]'::vector <-> '[1,2,4]'::vector
				""")
			.query(Double.class)
			.single();
		if (distance == null || Math.abs(distance - 1.0d) > 0.000001d) {
			throw new IllegalStateException(
					"Restored database pgvector distance probe returned an unexpected result");
		}
	}

	private void requireTable(String table) {
		Boolean exists = jdbc.sql("select to_regclass(:table) is not null")
			.param("table", "public." + table)
			.query(Boolean.class)
			.single();
		if (!Boolean.TRUE.equals(exists)) {
			throw new IllegalStateException("Restored database table is missing: " + table);
		}
	}

	private void requireColumns(String table, Set<String> required) {
		List<String> actual = jdbc.sql("""
				select column_name
				from information_schema.columns
				where table_schema = 'public' and table_name = :table
				""")
			.param("table", table)
			.query(String.class)
			.list();
		if (!actual.containsAll(required)) {
			throw new IllegalStateException(
					"Restored database table has an incomplete structure: " + table);
		}
	}

	private void verifyRevocationMetadata() {
		TriggerMetadata trigger = jdbc.sql("""
				select t.tgenabled,
					t.tgisinternal,
					t.tgtype,
					tn.nspname as table_schema,
					tc.relname as table_name,
					pn.nspname as function_schema,
					p.proname as function_name,
					p.prorettype::regtype::text as return_type,
					l.lanname as language,
					pg_get_triggerdef(t.oid, true) as trigger_definition,
					pg_get_functiondef(p.oid) as function_definition
				from pg_trigger t
				join pg_class tc on tc.oid = t.tgrelid
				join pg_namespace tn on tn.oid = tc.relnamespace
				join pg_proc p on p.oid = t.tgfoid
				join pg_namespace pn on pn.oid = p.pronamespace
				join pg_language l on l.oid = p.prolang
				where tn.nspname = 'public'
					and tc.relname = 'live_grant'
					and t.tgname = :triggerName
					and not t.tgisinternal
				""")
			.param("triggerName", TRIGGER_NAME)
			.query((rs, row) -> new TriggerMetadata(
					rs.getString("tgenabled"),
					rs.getBoolean("tgisinternal"),
					rs.getInt("tgtype"),
					rs.getString("table_schema"),
					rs.getString("table_name"),
					rs.getString("function_schema"),
					rs.getString("function_name"),
					rs.getString("return_type"),
					rs.getString("language"),
					rs.getString("trigger_definition"),
					rs.getString("function_definition")))
			.optional()
			.orElseThrow(() -> new IllegalStateException(
					"Restored database is missing the V5 revoked-grant trigger"));

		if (!"O".equals(trigger.enabled())
				|| trigger.internal()
				|| trigger.type() != EXPECTED_TRIGGER_TYPE
				|| !"public".equals(trigger.tableSchema())
				|| !"live_grant".equals(trigger.tableName())
				|| !"public".equals(trigger.functionSchema())
				|| !FUNCTION_NAME.equals(trigger.functionName())
				|| !"trigger".equals(trigger.returnType())
				|| !"plpgsql".equals(trigger.language())) {
			throw new IllegalStateException(
					"Restored V5 revoked-grant trigger metadata is invalid");
		}
		if (!EXPECTED_TRIGGER_DEFINITION.equals(normalizeWhitespace(trigger.definition()))) {
			throw new IllegalStateException(
					"Restored V5 revoked-grant trigger definition is invalid");
		}
		String normalizedFunctionDefinition = normalizeWhitespace(trigger.functionDefinition());
		if (!EXPECTED_FUNCTION_DEFINITION.equals(normalizedFunctionDefinition)) {
			throw new IllegalStateException(
					"Restored V5 revoked-grant trigger function definition is invalid"
							+ " expectedLength=" + EXPECTED_FUNCTION_DEFINITION.length()
							+ " actualLength=" + normalizedFunctionDefinition.length());
		}

		ConstraintMetadata constraint = jdbc.sql("""
				select c.contype,
					c.convalidated,
					n.nspname as table_schema,
					t.relname as table_name,
					pg_get_constraintdef(c.oid, true) as constraint_definition
				from pg_constraint c
				join pg_class t on t.oid = c.conrelid
				join pg_namespace n on n.oid = t.relnamespace
				where n.nspname = 'public'
					and t.relname = 'live_grant'
					and c.conname = :constraintName
				""")
			.param("constraintName", CONSTRAINT_NAME)
			.query((rs, row) -> new ConstraintMetadata(
					rs.getString("contype"),
					rs.getBoolean("convalidated"),
					rs.getString("table_schema"),
					rs.getString("table_name"),
					rs.getString("constraint_definition")))
			.optional()
			.orElseThrow(() -> new IllegalStateException(
					"Restored database is missing the V5 revoked-grant constraint"));

		if (!"c".equals(constraint.type())
				|| !constraint.validated()
				|| !"public".equals(constraint.tableSchema())
				|| !"live_grant".equals(constraint.tableName())
				|| !EXPECTED_CONSTRAINT_DEFINITION.equals(
						normalizeWhitespace(constraint.definition()))) {
			throw new IllegalStateException(
					"Restored V5 revoked-grant constraint definition is invalid");
		}
	}

	private void verifyRevocationBehavior() {
		UUID activeGrantId = UUID.randomUUID();
		UUID constraintProbeId = UUID.randomUUID();
		String activeGrantKey = "restore-trigger-probe-" + activeGrantId;
		String constraintProbeKey = "restore-constraint-probe-" + constraintProbeId;
		try (Connection connection = dataSource.getConnection()) {
			boolean previousAutoCommit = connection.getAutoCommit();
			connection.setAutoCommit(false);
			try {
				insertProbeGrant(connection, activeGrantId, activeGrantKey, "ACTIVE", null);
				try (PreparedStatement statement = connection.prepareStatement("""
						update live_grant
						set state = 'REVOKED',
							state_reason = 'Synthetic restore verification',
							updated_at = ?
						where id = ?
						""")) {
					statement.setTimestamp(1, Timestamp.from(Instant.now()));
					statement.setObject(2, activeGrantId);
					if (statement.executeUpdate() != 1) {
						throw new IllegalStateException(
								"Unable to create a synthetic REVOKED grant for verification");
					}
				}
				assertRevokedGrant(connection, activeGrantId);

				assertRejectedMutatingUpdate(connection, activeGrantId, """
						update live_grant set state = 'FROZEN', updated_at = ?
						where id = ?
						""");
				assertRejectedMutatingUpdate(connection, activeGrantId, """
						update live_grant set state = 'ACTIVE', updated_at = ?
						where id = ?
						""");
				assertRejectedMutatingUpdate(connection, activeGrantId, """
						update live_grant set revoked_at = null, updated_at = ?
						where id = ?
						""");
				assertRejectedMutatingUpdate(connection, activeGrantId, """
						update live_grant
						set state = 'ACTIVE', revoked_at = null, updated_at = ?
						where id = ?
						""");
				assertRevokedGrant(connection, activeGrantId);

				Savepoint constraintSavepoint = connection.setSavepoint("restore_constraint_probe");
				try {
					try (Statement statement = connection.createStatement()) {
						statement.execute(
								"alter table public.live_grant disable trigger " + TRIGGER_NAME);
					}
					SQLException rejected = null;
					try {
						insertProbeGrant(connection, constraintProbeId, constraintProbeKey,
								"ACTIVE", Timestamp.from(Instant.now()));
					}
					catch (SQLException exception) {
						rejected = exception;
					}
					if (rejected == null
							|| !"23514".equals(rejected.getSQLState())
							|| !rejected.getMessage().contains(CONSTRAINT_NAME)) {
						throw new IllegalStateException(
								"V5 revocation CHECK constraint did not reject an inconsistent grant",
								rejected);
					}
				}
				finally {
					connection.rollback(constraintSavepoint);
				}

				connection.rollback();
				assertProbeRowsAbsent(connection, activeGrantKey, constraintProbeKey);
			}
			catch (SQLException | RuntimeException exception) {
				connection.rollback();
				throw exception;
			}
			finally {
				connection.setAutoCommit(previousAutoCommit);
			}
		}
		catch (SQLException exception) {
			throw new IllegalStateException(
					"Restored database failed the V5 revocation behavior probe", exception);
		}
	}

	private void insertProbeGrant(Connection connection, UUID id, String grantKey, String state,
			Timestamp revokedAt) throws SQLException {
		try (PreparedStatement statement = connection.prepareStatement("""
				insert into live_grant
					(id, grant_key, environment, provider, model, data_policy, state,
						valid_from, expires_at, max_calls, max_input_tokens_per_call,
						max_output_tokens_per_call, max_cost_usd, input_usd_per_token,
						output_usd_per_token, deadline_ms, budget_scope, rate_source,
						rate_verified_on, cache_hit_input_usd_per_token,
						cache_miss_input_usd_per_token, state_reason, created_at, updated_at,
						revoked_at)
				values (?, ?, 'PRODUCT', 'api.deepseek.com', 'deepseek-flash',
					'PRODUCT_NON_SENSITIVE', ?, now() - interval '1 hour',
					now() + interval '1 hour', 1, 32768, 4096,
					?, 0.0000003, 0.0000012, 120000, 'product-global',
					'https://api-docs.deepseek.com/quick_start/pricing/', current_date,
					0.000000006, 0.0000003, null, now(), now(), ?)
				""")) {
			statement.setObject(1, id);
			statement.setString(2, grantKey);
			statement.setString(3, state);
			statement.setBigDecimal(4, new BigDecimal("1.00"));
			statement.setTimestamp(5, revokedAt);
			statement.executeUpdate();
		}
	}

	private void assertRevokedGrant(Connection connection, UUID id) throws SQLException {
		try (PreparedStatement statement = connection.prepareStatement("""
				select state, revoked_at is not null from live_grant where id = ?
				""")) {
			statement.setObject(1, id);
			try (ResultSet result = statement.executeQuery()) {
				if (!result.next()
						|| !"REVOKED".equals(result.getString(1))
						|| !result.getBoolean(2)) {
					throw new IllegalStateException(
							"V5 trigger did not establish a terminal REVOKED grant");
				}
			}
		}
	}

	private void assertRejectedMutatingUpdate(Connection connection, UUID id, String sql)
			throws SQLException {
		Savepoint savepoint = connection.setSavepoint("restore_update_probe");
		try {
			SQLException rejected = null;
			try (PreparedStatement statement = connection.prepareStatement(sql)) {
				statement.setTimestamp(1, Timestamp.from(Instant.now()));
				statement.setObject(2, id);
				statement.executeUpdate();
			}
			catch (SQLException exception) {
				rejected = exception;
			}
			if (rejected == null
					|| !"23514".equals(rejected.getSQLState())
					|| !rejected.getMessage().contains(
							"A revoked live grant is terminal and cannot be updated")) {
				throw new IllegalStateException(
						"V5 trigger did not reject an illegal revoked-grant mutation",
						rejected);
			}
		}
		finally {
			connection.rollback(savepoint);
		}
	}

	private void assertProbeRowsAbsent(Connection connection, String... grantKeys)
			throws SQLException {
		try (PreparedStatement statement = connection.prepareStatement("""
				select count(*) from live_grant where grant_key = any (?)
				""")) {
			statement.setArray(1, connection.createArrayOf("varchar", grantKeys));
			try (ResultSet result = statement.executeQuery()) {
				if (!result.next() || result.getLong(1) != 0) {
					throw new IllegalStateException(
							"V5 revocation behavior probe left persistent grants");
				}
			}
		}
	}

	private static String normalizeWhitespace(String value) {
		return value == null ? "" : value.replaceAll("\\s+", " ").trim();
	}

	private record TriggerMetadata(String enabled, boolean internal, int type, String tableSchema,
			String tableName, String functionSchema, String functionName, String returnType,
			String language, String definition, String functionDefinition) {
	}

	private record ConstraintMetadata(String type, boolean validated, String tableSchema,
			String tableName, String definition) {
	}

	private record ConstraintRow(String type, boolean validated, String definition) {
	}

	private record ColumnRow(String dataType, String nullable) {
	}

	private record IndexRow(boolean valid, boolean ready, String definition) {
	}
}
