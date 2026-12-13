package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

@DisplayName("F-14 knowledge foundation")
class KnowledgeApiIntegrationTests extends KnowledgeIntegrationTest {

	@Test
	void managesPrivateBasesDocumentsAndSourceThroughHttp() throws Exception {
		createAccount("knowledge-alice");
		createAccount("knowledge-bob");
		KnowledgeTestSupport.LoginResult alice = KnowledgeTestSupport.login(mockMvc,
				objectMapper, "knowledge-alice", PASSWORD);
		KnowledgeTestSupport.LoginResult bob = KnowledgeTestSupport.login(mockMvc, objectMapper,
				"knowledge-bob", PASSWORD);
		KnowledgeTestSupport.CsrfProof aliceCsrf = KnowledgeTestSupport.nonce(mockMvc,
				objectMapper, alice.session());
		KnowledgeTestSupport.CsrfProof bobCsrf = KnowledgeTestSupport.nonce(mockMvc, objectMapper,
				bob.session());

		UUID knowledgeBaseId = createBase(alice.session(), aliceCsrf, "Synthetic manual");
		assertThat(listBases(alice.session()).path("total").asLong()).isEqualTo(1);
		assertThat(listBases(bob.session()).path("total").asLong()).isZero();

		byte[] content = "Synthetic manual\n\nFact: local knowledge stays private.\n<b>not html</b>"
			.getBytes(StandardCharsets.UTF_8);
		MvcResult uploaded = upload(alice.session(), aliceCsrf, knowledgeBaseId, "manual.md",
				"text/markdown", content)
			.andExpect(status().isCreated())
			.andReturn();
		JsonNode document = json(uploaded);
		UUID documentId = UUID.fromString(document.path("id").asText());
		assertThat(document.path("status").asText()).isEqualTo("UPLOADED");
		assertThat(document.path("versionNumber").asInt()).isEqualTo(1);
		assertThat(document.path("byteSize").asInt()).isEqualTo(content.length);

		MvcResult documents = mockMvc.perform(get(
				"/api/knowledge-bases/{kb}/documents", knowledgeBaseId)
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.session(alice.session()))
			.andExpect(status().isOk())
			.andReturn();
		assertThat(json(documents).path("total").asLong()).isEqualTo(1);
		mockMvc.perform(get("/api/knowledge-bases/{kb}/documents/{doc}", knowledgeBaseId,
				documentId)
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.session(alice.session()))
			.andExpect(status().isOk());
		MvcResult source = mockMvc.perform(get(
				"/api/knowledge-bases/{kb}/documents/{doc}/source", knowledgeBaseId, documentId)
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.session(alice.session()))
			.andExpect(status().isOk())
			.andReturn();
		assertThat(source.getResponse().getContentAsByteArray()).isEqualTo(content);

		mockMvc.perform(patch("/api/knowledge-bases/{id}", knowledgeBaseId)
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, KnowledgeTestSupport.ORIGIN)
				.header(KnowledgeTestSupport.CSRF_HEADER, aliceCsrf.token())
				.cookie(aliceCsrf.cookie())
				.session(alice.session())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"name\":\"Renamed manual\"}"))
			.andExpect(status().isOk())
			.andExpect(result -> assertThat(json(result).path("name").asText())
				.isEqualTo("Renamed manual"));

		mockMvc.perform(get("/api/knowledge-bases/{id}", knowledgeBaseId)
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.session(bob.session()))
			.andExpect(status().isNotFound());
		mockMvc.perform(get("/api/knowledge-bases/{id}/documents", knowledgeBaseId)
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.session(bob.session()))
			.andExpect(status().isNotFound());
		mockMvc.perform(get("/api/knowledge-bases/{kb}/documents/{doc}/source",
				knowledgeBaseId, documentId)
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.session(bob.session()))
			.andExpect(status().isNotFound());
		upload(bob.session(), bobCsrf, knowledgeBaseId, "cross.txt", "text/plain",
				"Synthetic cross-account upload".getBytes(StandardCharsets.UTF_8))
			.andExpect(status().isNotFound());
		mockMvc.perform(delete("/api/knowledge-bases/{kb}/documents/{doc}", knowledgeBaseId,
				documentId)
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, KnowledgeTestSupport.ORIGIN)
				.header(KnowledgeTestSupport.CSRF_HEADER, bobCsrf.token())
				.cookie(bobCsrf.cookie())
				.session(bob.session()))
			.andExpect(status().isNotFound());
		mockMvc.perform(delete("/api/knowledge-bases/{id}", knowledgeBaseId)
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, KnowledgeTestSupport.ORIGIN)
				.header(KnowledgeTestSupport.CSRF_HEADER, bobCsrf.token())
				.cookie(bobCsrf.cookie())
				.session(bob.session()))
			.andExpect(status().isNotFound());

		mockMvc.perform(delete("/api/knowledge-bases/{kb}/documents/{doc}", knowledgeBaseId,
				documentId)
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, KnowledgeTestSupport.ORIGIN)
				.header(KnowledgeTestSupport.CSRF_HEADER, aliceCsrf.token())
				.cookie(aliceCsrf.cookie())
				.session(alice.session()))
			.andExpect(status().isNoContent());
		assertThat(jdbc.sql("select count(*) from knowledge_document_version")
			.query(Long.class)
			.single()).isZero();
		upload(alice.session(), aliceCsrf, knowledgeBaseId, "remaining.txt", "text/plain",
				"Synthetic remaining document".getBytes(StandardCharsets.UTF_8))
			.andExpect(status().isCreated());
		mockMvc.perform(delete("/api/knowledge-bases/{id}", knowledgeBaseId)
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, KnowledgeTestSupport.ORIGIN)
				.header(KnowledgeTestSupport.CSRF_HEADER, aliceCsrf.token())
				.cookie(aliceCsrf.cookie())
				.session(alice.session()))
			.andExpect(status().isNoContent());
		mockMvc.perform(get("/api/knowledge-bases/{id}", knowledgeBaseId)
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.session(alice.session()))
			.andExpect(status().isNotFound());
		assertThat(jdbc.sql("select count(*) from knowledge_base")
			.query(Long.class)
			.single()).isZero();
		assertThat(jdbc.sql("select count(*) from knowledge_document")
			.query(Long.class)
			.single()).isZero();
		assertThat(jdbc.sql("select count(*) from knowledge_document_version")
			.query(Long.class)
			.single()).isZero();
	}

	@Test
	void rejectsUnsafeFilesAndInvalidBodiesBeforePersistence() throws Exception {
		createAccount("knowledge-files");
		KnowledgeTestSupport.LoginResult login = KnowledgeTestSupport.login(mockMvc,
				objectMapper, "knowledge-files", PASSWORD);
		KnowledgeTestSupport.CsrfProof csrf = KnowledgeTestSupport.nonce(mockMvc, objectMapper,
				login.session());
		UUID knowledgeBaseId = createBase(login.session(), csrf, "File policy");

		assertRejected(login.session(), csrf, knowledgeBaseId, "empty.txt", "text/plain",
				new byte[0], 400, "empty_file");
		assertRejected(login.session(), csrf, knowledgeBaseId, "blank.txt", "text/plain",
				"   \n".getBytes(StandardCharsets.UTF_8), 400, "empty_file");
		assertRejected(login.session(), csrf, knowledgeBaseId, "invalid.txt", "text/plain",
				new byte[] { (byte) 0xC3, 0x28 }, 400, "invalid_utf8");
		assertRejected(login.session(), csrf, knowledgeBaseId, "large.txt", "text/plain",
				"a".repeat(65537).getBytes(StandardCharsets.UTF_8), 413, "file_too_large");
		assertRejected(login.session(), csrf, knowledgeBaseId, "unsupported.pdf", "text/plain",
				"Synthetic PDF bytes".getBytes(StandardCharsets.UTF_8), 415,
				"unsupported_file_type");
		assertRejected(login.session(), csrf, knowledgeBaseId, "../secret.txt", "text/plain",
				"Synthetic path".getBytes(StandardCharsets.UTF_8), 400, "invalid_filename");
		assertRejected(login.session(), csrf, knowledgeBaseId, "..\\secret.txt", "text/plain",
				"Synthetic path".getBytes(StandardCharsets.UTF_8), 400, "invalid_filename");
		assertRejected(login.session(), csrf, knowledgeBaseId, "control.txt", "text/plain",
				"ok\u0000bad".getBytes(StandardCharsets.UTF_8), 400, "invalid_text");
		assertRejected(login.session(), csrf, knowledgeBaseId, "line\nbreak.txt", "text/plain",
				"Synthetic line".getBytes(StandardCharsets.UTF_8), 400, "invalid_filename");
		assertRejected(login.session(), csrf, knowledgeBaseId, "tab\tname.txt", "text/plain",
				"Synthetic tab".getBytes(StandardCharsets.UTF_8), 400, "invalid_filename");
		assertRejected(login.session(), csrf, knowledgeBaseId, "c1\u0085name.txt", "text/plain",
				"Synthetic C1".getBytes(StandardCharsets.UTF_8), 400, "invalid_filename");
		assertRejected(login.session(), csrf, knowledgeBaseId, "manual.txt\n", "text/plain",
				"Synthetic trailing newline".getBytes(StandardCharsets.UTF_8), 400,
				"invalid_filename");
		assertRejected(login.session(), csrf, knowledgeBaseId, "manual.txt\t", "text/plain",
				"Synthetic trailing tab".getBytes(StandardCharsets.UTF_8), 400,
				"invalid_filename");
		assertRejected(login.session(), csrf, knowledgeBaseId, "too-big.txt", "text/plain",
				"a".repeat(129 * 1024).getBytes(StandardCharsets.UTF_8), 413,
				"request_too_large");

		MvcResult unicode = upload(login.session(), csrf, knowledgeBaseId, "手册.txt",
				"text/plain", "Synthetic Unicode filename".getBytes(StandardCharsets.UTF_8))
			.andExpect(status().isCreated())
			.andReturn();
		UUID unicodeDocumentId = UUID.fromString(json(unicode).path("id").asText());
		mockMvc.perform(delete("/api/knowledge-bases/{kb}/documents/{doc}", knowledgeBaseId,
				unicodeDocumentId)
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, KnowledgeTestSupport.ORIGIN)
				.header(KnowledgeTestSupport.CSRF_HEADER, csrf.token())
				.cookie(csrf.cookie())
				.session(login.session()))
			.andExpect(status().isNoContent());

		assertThat(jdbc.sql("select count(*) from knowledge_document")
			.query(Long.class)
			.single()).isZero();
		assertThat(jdbc.sql("select count(*) from knowledge_document_version")
			.query(Long.class)
			.single()).isZero();
	}

	@Test
	void serializesConcurrentUploadsAtTheOneMiBAccountLimit() throws Exception {
		UUID accountId = createAccount("knowledge-quota");
		UUID knowledgeBaseId = knowledge.create(accountId, "Quota library").id();
		for (int index = 0; index < 15; index++) {
			knowledge.upload(accountId, knowledgeBaseId, "chunk-" + index + ".txt",
					"a".repeat(64 * 1024).getBytes(StandardCharsets.UTF_8));
			awaitIngestionIdle();
		}
		knowledge.upload(accountId, knowledgeBaseId, "chunk-15.txt",
				"a".repeat(16 * 1024).getBytes(StandardCharsets.UTF_8));
		awaitIngestionIdle();

		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			Callable<Object> first = () -> uploadOutcome(accountId, knowledgeBaseId,
					"concurrent-a.txt");
			Callable<Object> second = () -> uploadOutcome(accountId, knowledgeBaseId,
					"concurrent-b.txt");
			List<Future<Object>> results = executor.invokeAll(List.of(first, second), 20,
					TimeUnit.SECONDS);
			int successes = 0;
			int quotaFailures = 0;
			for (Future<Object> result : results) {
				Object outcome = result.get();
				if (outcome instanceof DocumentView) {
					successes++;
				}
				else if (outcome instanceof String code && "account_storage_limit".equals(code)) {
					quotaFailures++;
				}
			}
			assertThat(successes).isEqualTo(1);
			assertThat(quotaFailures).isEqualTo(1);
		}
		finally {
			executor.shutdownNow();
		}
		long totalBytes = jdbc.sql("""
				select coalesce(sum(v.byte_size), 0)
				from knowledge_document_version v
				join knowledge_document d on d.id = v.document_id
				where d.account_id = :accountId
				""")
			.param("accountId", accountId)
			.query(Long.class)
			.single();
		assertThat(totalBytes).isEqualTo(1008L * 1024L);
		assertThat(jdbc.sql("select count(*) from knowledge_document")
			.query(Long.class)
			.single()).isEqualTo(17);
	}

	private void awaitIngestionIdle() throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
		while (ingestion.hasRunningIngestion() && System.nanoTime() < deadline) {
			Thread.sleep(25);
		}
		assertThat(ingestion.hasRunningIngestion()).isFalse();
	}

	@Test
	void searchesAndReplacesThroughHttpWithAccountIsolation() throws Exception {
		createAccount("knowledge-http-search");
		createAccount("knowledge-http-other");
		KnowledgeTestSupport.LoginResult alice = KnowledgeTestSupport.login(mockMvc,
				objectMapper, "knowledge-http-search", PASSWORD);
		KnowledgeTestSupport.LoginResult bob = KnowledgeTestSupport.login(mockMvc,
				objectMapper, "knowledge-http-other", PASSWORD);
		KnowledgeTestSupport.CsrfProof aliceCsrf = KnowledgeTestSupport.nonce(mockMvc,
				objectMapper, alice.session());
		KnowledgeTestSupport.CsrfProof bobCsrf = KnowledgeTestSupport.nonce(mockMvc,
				objectMapper, bob.session());
		UUID accountId = jdbc.sql("select id from account where username = :username")
			.param("username", "knowledge-http-search")
			.query(UUID.class)
			.single();
		UUID knowledgeBaseId = createBase(alice.session(), aliceCsrf, "HTTP search");
		MvcResult uploaded = upload(alice.session(), aliceCsrf, knowledgeBaseId, "manual.txt",
				"text/plain", "Synthetic refund policy within thirty days."
					.getBytes(StandardCharsets.UTF_8))
			.andExpect(status().isCreated())
			.andReturn();
		UUID documentId = UUID.fromString(json(uploaded).path("id").asText());
		DocumentView ready = awaitReady(accountId, knowledgeBaseId, documentId);

		mockMvc.perform(post("/api/knowledge-bases/{id}/search", knowledgeBaseId)
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, KnowledgeTestSupport.ORIGIN)
				.header(KnowledgeTestSupport.CSRF_HEADER, aliceCsrf.token())
				.cookie(aliceCsrf.cookie())
				.session(alice.session())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"query\":\"synthetic refund policy\",\"limit\":5}"))
			.andExpect(status().isOk())
			.andExpect(result -> assertThat(result.getResponse().getContentAsString(
					StandardCharsets.UTF_8)).contains("manual.txt").contains("thirty days"));

		mockMvc.perform(post("/api/knowledge-bases/{id}/search", knowledgeBaseId)
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, KnowledgeTestSupport.ORIGIN)
				.header(KnowledgeTestSupport.CSRF_HEADER, bobCsrf.token())
				.cookie(bobCsrf.cookie())
				.session(bob.session())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"query\":\"synthetic refund policy\",\"limit\":5}"))
			.andExpect(status().isNotFound());

		MvcResult replaced = mockMvc.perform(put(
				"/api/knowledge-bases/{kb}/documents/{doc}/content", knowledgeBaseId, documentId)
				.param("filename", "manual-v2.txt")
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, KnowledgeTestSupport.ORIGIN)
				.header(KnowledgeTestSupport.CSRF_HEADER, aliceCsrf.token())
				.cookie(aliceCsrf.cookie())
				.session(alice.session())
				.contentType(MediaType.TEXT_PLAIN)
				.content("Synthetic shipping policy after dispatch."
					.getBytes(StandardCharsets.UTF_8)))
			.andExpect(status().isOk())
			.andReturn();
		assertThat(json(replaced).path("versionNumber").asInt()).isEqualTo(2);
		DocumentView active = awaitReadyVersion(accountId, knowledgeBaseId, documentId, 2);
		assertThat(active.activeVersionId()).isNotEqualTo(ready.activeVersionId());
	}

	@Test
	void rollsBackDocumentCreationWhenVersionInsertionFails() {
		UUID accountId = createAccount("knowledge-rollback");
		UUID knowledgeBaseId = knowledge.create(accountId, "Rollback library").id();
		jdbc.sql("""
				create function reject_knowledge_version() returns trigger language plpgsql as $$
				begin
				    raise exception 'synthetic knowledge version rejection';
				end;
				$$
				""").update();
		jdbc.sql("""
				create trigger knowledge_version_rejection
				before insert on knowledge_document_version
				for each row execute function reject_knowledge_version()
				""").update();
		try {
			assertThatThrownBy(() -> knowledge.upload(accountId, knowledgeBaseId, "failure.txt",
					"Synthetic rollback".getBytes(StandardCharsets.UTF_8)))
				.isInstanceOf(DataAccessException.class)
				.hasMessageContaining("synthetic knowledge version rejection");
		}
		finally {
			jdbc.sql("drop trigger knowledge_version_rejection on knowledge_document_version")
				.update();
			jdbc.sql("drop function reject_knowledge_version()").update();
		}
		assertThat(jdbc.sql("select count(*) from knowledge_document")
			.query(Long.class)
			.single()).isZero();
		assertThat(jdbc.sql("select count(*) from knowledge_document_version")
			.query(Long.class)
			.single()).isZero();
	}

	@Test
	void installsAndExecutesRealPgvectorOperators() {
		String extensionVersion = jdbc.sql("""
				select extversion from pg_extension where extname = 'vector'
				""").query(String.class).single();
		assertThat(extensionVersion).isNotBlank();
		assertThat(jdbc.sql("select vector_dims('[1,2,3]'::vector)")
			.query(Integer.class)
			.single()).isEqualTo(3);
		assertThat(jdbc.sql("select '[1,2,3]'::vector <-> '[1,2,4]'::vector")
			.query(Double.class)
			.single()).isEqualTo(1.0d);
		assertThat(jdbc.sql("select 1 - ('[1,0]'::vector <=> '[1,0]'::vector)")
			.query(Double.class)
			.single()).isEqualTo(1.0d);
	}

	private Object uploadOutcome(UUID accountId, UUID knowledgeBaseId, String filename) {
		try {
			return knowledge.upload(accountId, knowledgeBaseId, filename,
					"b".repeat(32 * 1024).getBytes(StandardCharsets.UTF_8));
		}
		catch (KnowledgeApiException exception) {
			return exception.code();
		}
	}

	private DocumentView awaitReady(UUID accountId, UUID knowledgeBaseId, UUID documentId)
			throws InterruptedException {
		return awaitReadyVersion(accountId, knowledgeBaseId, documentId, 1);
	}

	private DocumentView awaitReadyVersion(UUID accountId, UUID knowledgeBaseId,
			UUID documentId, int versionNumber) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		DocumentView latest = null;
		while (System.nanoTime() < deadline) {
			latest = knowledge.document(accountId, knowledgeBaseId, documentId);
			if (latest.versionNumber() == versionNumber && "READY".equals(latest.versionStatus())) {
				return latest;
			}
			Thread.sleep(25);
		}
		throw new AssertionError("Document version did not become READY: " + latest);
	}

	private UUID createBase(MockHttpSession session, KnowledgeTestSupport.CsrfProof csrf,
			String name) throws Exception {
		MvcResult result = mockMvc.perform(post("/api/knowledge-bases")
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, KnowledgeTestSupport.ORIGIN)
				.header(KnowledgeTestSupport.CSRF_HEADER, csrf.token())
				.cookie(csrf.cookie())
				.session(session)
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"name\":\"" + name + "\"}"))
			.andExpect(status().isCreated())
			.andReturn();
		return UUID.fromString(json(result).path("id").asText());
	}

	private JsonNode listBases(MockHttpSession session) throws Exception {
		MvcResult result = mockMvc.perform(get("/api/knowledge-bases")
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.session(session))
			.andExpect(status().isOk())
			.andReturn();
		return json(result);
	}

	private org.springframework.test.web.servlet.ResultActions upload(MockHttpSession session,
			KnowledgeTestSupport.CsrfProof csrf, UUID knowledgeBaseId, String filename,
			String contentType, byte[] content) throws Exception {
		return mockMvc.perform(post("/api/knowledge-bases/{id}/documents", knowledgeBaseId)
			.param("filename", filename)
			.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
			.header(HttpHeaders.ORIGIN, KnowledgeTestSupport.ORIGIN)
			.header(KnowledgeTestSupport.CSRF_HEADER, csrf.token())
			.cookie(csrf.cookie())
			.session(session)
			.contentType(MediaType.parseMediaType(contentType))
			.content(content));
	}

	private void assertRejected(MockHttpSession session,
			KnowledgeTestSupport.CsrfProof csrf, UUID knowledgeBaseId, String filename,
			String contentType, byte[] content, int expectedStatus, String expectedCode)
			throws Exception {
		MvcResult result = upload(session, csrf, knowledgeBaseId, filename, contentType, content)
			.andReturn();
		assertThat(result.getResponse().getStatus()).isEqualTo(expectedStatus);
		assertThat(json(result).path("code").asText()).isEqualTo(expectedCode);
	}

	private JsonNode json(MvcResult result) throws Exception {
		return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
	}

}
