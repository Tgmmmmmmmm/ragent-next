package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.ragent.next.application.RestoreVerificationService;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class RestoreVerificationServiceTests {

	@AfterAll
	static void dropIsolatedDatabases() {
		PostgresTestSupport.dropCreatedDatabases(RestoreVerificationServiceTests.class);
	}

	@Test
	void verifiesCurrentSemanticsAndRollsBackItsBehaviorProbe() {
		Fixture fixture = fixture("normal_semantics");

		String result = fixture.service().verifyCurrent();

		assertThat(result)
			.contains("flywayVersion=8")
			.contains("knowledgeFoundation=PASS")
			.contains("knowledgeConstraints=SEMANTIC_PASS")
			.contains("knowledgeIngestion=PASS")
			.contains("chunkVectors=PASS")
			.contains("knowledgeIndexes=PASS")
			.contains("vectorExtension=1.0.0 EXACT_PASS")
			.contains("revocationTrigger=SEMANTIC_PASS")
			.contains("revocationConstraint=SEMANTIC_PASS")
			.contains("revocationProbe=ROLLED_BACK");
		assertThat(fixture.jdbc().sql("select count(*) from live_grant")
			.query(Long.class)
			.single()).isZero();
	}

	@Test
	void rejectsNoopFunctionAndTrueConstraintWithMatchingNames() {
		Fixture fixture = fixture("noop_semantics");
		fixture.jdbc().sql("""
				create or replace function ragent_guard_live_grant_revocation()
				returns trigger language plpgsql as $$
				begin
				    return new;
				end;
				$$
				""").update();
		fixture.jdbc().sql("""
				alter table live_grant drop constraint live_grant_revocation_fact
				""").update();
		fixture.jdbc().sql("""
				alter table live_grant
					add constraint live_grant_revocation_fact check (true)
				""").update();

		assertThatThrownBy(fixture.service()::verifyCurrent)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("trigger function definition is invalid");
	}

	@Test
	void rejectsDisabledTriggerDespiteMatchingNames() {
		Fixture fixture = fixture("disabled_trigger");
		fixture.jdbc().sql("""
				alter table live_grant disable trigger live_grant_revocation_guard
				""").update();

		assertThatThrownBy(fixture.service()::verifyCurrent)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("trigger metadata is invalid");
	}

	@Test
	void rejectsMissingKnowledgeOwnerForeignKey() {
		Fixture fixture = fixture("missing_knowledge_fk");
		fixture.jdbc().sql("""
				alter table knowledge_document drop constraint knowledge_document_kb_owner_fk
				""").update();

		assertThatThrownBy(fixture.service()::verifyCurrent)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining(
					"missing Knowledge constraint: knowledge_document.knowledge_document_kb_owner_fk");
	}

	@Test
	void rejectsWeakenedKnowledgeCheckConstraint() {
		Fixture fixture = fixture("weakened_knowledge_check");
		fixture.jdbc().sql("""
				alter table knowledge_document drop constraint knowledge_document_status_valid
				""").update();
		fixture.jdbc().sql("""
				alter table knowledge_document
					add constraint knowledge_document_status_valid check (true)
				""").update();

		assertThatThrownBy(fixture.service()::verifyCurrent)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining(
					"invalid Knowledge constraint: knowledge_document.knowledge_document_status_valid");
	}

	@Test
	void rejectsMissingKnowledgeIndex() {
		Fixture fixture = fixture("missing_knowledge_index");
		fixture.jdbc().sql("drop index knowledge_document_account_idx").update();

		assertThatThrownBy(fixture.service()::verifyCurrent)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("missing Knowledge index: knowledge_document_account_idx");
	}

	@Test
	void rejectsStatusConstraintWeakenedWithOrTrue() {
		Fixture fixture = fixture("or_true_knowledge_check");
		fixture.jdbc().sql("""
				alter table knowledge_document drop constraint knowledge_document_status_valid
				""").update();
		fixture.jdbc().sql("""
				alter table knowledge_document
					add constraint knowledge_document_status_valid
					check (status in ('UPLOADED') or true)
				""").update();

		assertThatThrownBy(fixture.service()::verifyCurrent)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining(
					"invalid Knowledge constraint: knowledge_document.knowledge_document_status_valid");
	}

	@Test
	void rejectsDroppedNotNullKnowledgeColumn() {
		Fixture fixture = fixture("dropped_not_null");
		fixture.jdbc().sql("""
				alter table knowledge_document alter column account_id drop not null
				""").update();

		assertThatThrownBy(fixture.service()::verifyCurrent)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining(
					"invalid Knowledge column: knowledge_document.account_id");
	}

	@Test
	void rejectsIndexWithSameNameOnWrongTable() {
		Fixture fixture = fixture("wrong_index_table");
		fixture.jdbc().sql("drop index knowledge_document_account_idx").update();
		fixture.jdbc().sql("""
				create index knowledge_document_account_idx
				on knowledge_base (updated_at)
				""").update();

		assertThatThrownBy(fixture.service()::verifyCurrent)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("invalid Knowledge index: knowledge_document_account_idx");
	}

	@Test
	void rejectsInvalidKnowledgeIndexState() {
		Fixture fixture = fixture("invalid_index_state");
		fixture.jdbc().sql("""
				update pg_index
				set indisvalid = false, indisready = false
				where indexrelid = 'public.knowledge_document_account_idx'::regclass
				""").update();

		assertThatThrownBy(fixture.service()::verifyCurrent)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("invalid Knowledge index: knowledge_document_account_idx");
	}

	@Test
	void rejectsUnsupportedPgvectorVersion() {
		Fixture fixture = fixture("unsupported_vector_version");
		fixture.jdbc().sql("""
				update pg_extension set extversion = '0.8.0' where extname = 'vector'
				""").update();

		assertThatThrownBy(fixture.service()::verifyCurrent)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("pgvector extension version must be 1.0.0");
	}

	@Test
	void rejectsDisabledKnowledgeVersionImmutabilityTrigger() {
		Fixture fixture = fixture("disabled_knowledge_immutability");
		fixture.jdbc().sql("""
				alter table knowledge_document_version
					disable trigger knowledge_version_content_immutable
				""").update();

		assertThatThrownBy(fixture.service()::verifyCurrent)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("Knowledge immutability trigger is invalid");
	}

	@Test
	void rejectsMissingChunkVectorConstraint() {
		Fixture fixture = fixture("missing_chunk_vector_constraint");
		fixture.jdbc().sql("""
				alter table knowledge_chunk drop constraint knowledge_chunk_embedding_dimension
				""").update();

		assertThatThrownBy(fixture.service()::verifyCurrent)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("missing Knowledge constraint: knowledge_chunk.knowledge_chunk_embedding_dimension");
	}

	@Test
	void rejectsWeakenedRagPurposeBindingConstraint() {
		Fixture fixture = fixture("weakened_rag_binding");
		fixture.jdbc().sql("""
				alter table conversation drop constraint conversation_purpose_binding
				""").update();
		fixture.jdbc().sql("""
				alter table conversation
					add constraint conversation_purpose_binding check (true)
				""").update();

		assertThatThrownBy(fixture.service()::verifyCurrent)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining(
					"invalid RAG constraint: conversation.conversation_purpose_binding");
	}

	@Test
	void acceptsPostgresRestoredPurposeConstraintDefinition() {
		Fixture fixture = fixture("restored_rag_purpose_definition");
		fixture.jdbc().sql("""
				alter table conversation drop constraint conversation_purpose_valid
				""").update();
		fixture.jdbc().sql("""
				alter table conversation
					add constraint conversation_purpose_valid
					check (purpose::text = any (
						array['CHAT'::character varying::text, 'RAG'::character varying::text]
					))
				""").update();

		assertThat(fixture.service().verifyCurrent()).contains("ragChat=PASS");
	}

	@Test
	void rejectsMissingRagCitationIndex() {
		Fixture fixture = fixture("missing_rag_citation_index");
		fixture.jdbc().sql("drop index chat_turn_citation_document_idx").update();

		assertThatThrownBy(fixture.service()::verifyCurrent)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining(
					"missing RAG index: chat_turn_citation_document_idx");
	}

	@Test
	void rejectsRagGrantDefaultThatEnablesNewGrants() {
		Fixture fixture = fixture("rag_grant_default");
		fixture.jdbc().sql("""
				alter table live_grant alter column rag_allowed set default true
				""").update();

		assertThatThrownBy(fixture.service()::verifyCurrent)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("invalid RAG default: live_grant.rag_allowed");
	}

	@Test
	void rejectsPersistedCitationEvidenceText() {
		Fixture fixture = fixture("rag_citation_evidence_text");
		fixture.jdbc().sql("""
				alter table chat_turn_citation add column evidence_text text
				""").update();

		assertThatThrownBy(fixture.service()::verifyCurrent)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining(
					"forbidden RAG column: chat_turn_citation.evidence_text");
	}

	@Test
	void rejectsNoopKnowledgeImmutabilityFunctionWithMisleadingComment() {
		Fixture fixture = fixture("noop_knowledge_immutability");
		fixture.jdbc().sql("""
				create or replace function ragent_guard_knowledge_version_content()
				returns trigger language plpgsql as $$
				begin
				    -- Knowledge version content is immutable
				    return new;
				end;
				$$
				""").update();

		assertThatThrownBy(fixture.service()::verifyCurrent)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("Knowledge immutability trigger did not reject content mutation");
	}

	@Test
	void rejectsKnowledgeImmutabilityFunctionThatGuardsTheWrongColumn() {
		Fixture fixture = fixture("wrong_knowledge_immutability");
		fixture.jdbc().sql("""
				create or replace function ragent_guard_knowledge_version_content()
				returns trigger language plpgsql as $$
				begin
				    if new.status <> old.status then
				        raise exception 'Knowledge version content is immutable'
				            using errcode = '23514';
				    end if;
				    return new;
				end;
				$$;
				""").update();

		assertThatThrownBy(fixture.service()::verifyCurrent)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("Knowledge immutability trigger did not reject content mutation");
	}

	private static Fixture fixture(String purpose) {
		String databaseUrl = PostgresTestSupport.createIsolatedDatabase(
				"restore_verification_" + purpose);
		DriverManagerDataSource dataSource = new DriverManagerDataSource(
				databaseUrl, PostgresTestSupport.username(), PostgresTestSupport.password());
		Flyway.configure()
			.dataSource(dataSource)
			.locations("classpath:db/migration")
			.load()
			.migrate();
		JdbcClient jdbc = JdbcClient.create(dataSource);
		jdbc.sql("""
				update product_budget_guard
				set state = 'FROZEN', state_reason = 'Synthetic restore verification'
				where id = 1
				""").update();
		return new Fixture(new RestoreVerificationService(dataSource, jdbc), jdbc);
	}

	private record Fixture(RestoreVerificationService service, JdbcClient jdbc) {
	}
}
