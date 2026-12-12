package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

class KnowledgeConcurrencyTests extends KnowledgeIntegrationTest {

	@Test
	void blocksKnowledgeAccessAfterAccountDisable() throws Exception {
		createAccount("knowledge-disabled");
		KnowledgeTestSupport.LoginResult login = KnowledgeTestSupport.login(mockMvc,
				objectMapper, "knowledge-disabled", PASSWORD);
		KnowledgeTestSupport.CsrfProof csrf = KnowledgeTestSupport.nonce(mockMvc, objectMapper,
				login.session());
		UUID accountId = jdbc.sql("select id from account where username = :username")
			.param("username", "knowledge-disabled")
			.query(UUID.class)
			.single();
		UUID knowledgeBaseId = knowledge.create(accountId, "Disabled library").id();
		knowledge.upload(accountId, knowledgeBaseId, "before-disable.txt",
				"Synthetic disabled".getBytes(StandardCharsets.UTF_8));
		long documentsBefore = jdbc.sql("select count(*) from knowledge_document")
			.query(Long.class)
			.single();

		jdbc.sql("update account set enabled = false where id = :id")
			.param("id", accountId)
			.update();

		mockMvc.perform(get("/api/knowledge-bases")
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.session(login.session()))
			.andExpect(status().isUnauthorized());
		mockMvc.perform(post("/api/knowledge-bases/{id}/documents", knowledgeBaseId)
				.param("filename", "after-disable.txt")
				.header(HttpHeaders.HOST, KnowledgeTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, KnowledgeTestSupport.ORIGIN)
				.header(KnowledgeTestSupport.CSRF_HEADER, csrf.token())
				.cookie(csrf.cookie())
				.session(login.session())
				.contentType(MediaType.TEXT_PLAIN)
				.content("Synthetic disabled".getBytes(StandardCharsets.UTF_8)))
			.andExpect(status().isUnauthorized());
		assertThat(jdbc.sql("select count(*) from knowledge_document")
			.query(Long.class)
			.single()).isEqualTo(documentsBefore);
	}

	@Test
	void serializesKnowledgeBaseDeleteAgainstUploadAndLeavesNoPartialRows() throws Exception {
		UUID accountId = createAccount("knowledge-delete-race");
		UUID knowledgeBaseId = knowledge.create(accountId, "Delete race").id();
		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			CyclicBarrier barrier = new CyclicBarrier(2);
			Future<Object> upload = executor.submit(() -> {
				barrier.await(10, TimeUnit.SECONDS);
				try {
					return knowledge.upload(accountId, knowledgeBaseId, "racing.txt",
							"Synthetic race".getBytes(StandardCharsets.UTF_8));
				}
				catch (KnowledgeApiException exception) {
					return exception.code();
				}
			});
			Future<Object> delete = executor.submit(() -> {
				barrier.await(10, TimeUnit.SECONDS);
				knowledge.delete(accountId, knowledgeBaseId);
				return "deleted";
			});
			Object uploadOutcome = upload.get(20, TimeUnit.SECONDS);
			Object deleteOutcome = delete.get(20, TimeUnit.SECONDS);
			assertThat(deleteOutcome).isEqualTo("deleted");
			assertThat(uploadOutcome).isInstanceOfAny(DocumentView.class, String.class);
			if (uploadOutcome instanceof String code) {
				assertThat(code).isEqualTo("knowledge_not_found");
			}
		}
		finally {
			executor.shutdownNow();
		}
		assertThatThrownBy(() -> knowledge.get(accountId, knowledgeBaseId))
			.isInstanceOf(KnowledgeApiException.class)
			.extracting(exception -> ((KnowledgeApiException) exception).code())
			.isEqualTo("knowledge_not_found");
		assertThat(jdbc.sql("select count(*) from knowledge_base where id = :id")
			.param("id", knowledgeBaseId)
			.query(Long.class)
			.single()).isZero();
		assertThat(jdbc.sql("select count(*) from knowledge_document where knowledge_base_id = :id")
			.param("id", knowledgeBaseId)
			.query(Long.class)
			.single()).isZero();
		assertThat(jdbc.sql("select count(*) from knowledge_document_version")
			.query(Long.class)
			.single()).isZero();
	}

	@Test
	void serializesDocumentDeleteAgainstSourceReadWithoutCrossAccountEffect() throws Exception {
		UUID accountId = createAccount("knowledge-source-race");
		UUID knowledgeBaseId = knowledge.create(accountId, "Source race").id();
		byte[] content = "Synthetic source race".getBytes(StandardCharsets.UTF_8);
		DocumentView document = knowledge.upload(accountId, knowledgeBaseId, "source.txt", content);
		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			CyclicBarrier barrier = new CyclicBarrier(2);
			Future<Object> source = executor.submit(() -> {
				barrier.await(10, TimeUnit.SECONDS);
				try {
					return knowledge.source(accountId, knowledgeBaseId, document.id()).bytes();
				}
				catch (KnowledgeApiException exception) {
					return exception.code();
				}
			});
			Future<Object> delete = executor.submit(() -> {
				barrier.await(10, TimeUnit.SECONDS);
				knowledge.deleteDocument(accountId, knowledgeBaseId, document.id());
				return "deleted";
			});
			Object sourceOutcome = source.get(20, TimeUnit.SECONDS);
			Object deleteOutcome = delete.get(20, TimeUnit.SECONDS);
			assertThat(deleteOutcome).isEqualTo("deleted");
			assertThat(sourceOutcome).isInstanceOfAny(byte[].class, String.class);
			if (sourceOutcome instanceof byte[] bytes) {
				assertThat(bytes).isEqualTo(content);
			}
			else {
				assertThat(sourceOutcome).isEqualTo("knowledge_not_found");
			}
		}
		finally {
			executor.shutdownNow();
		}
		assertThatThrownBy(() -> knowledge.source(accountId, knowledgeBaseId, document.id()))
			.isInstanceOf(KnowledgeApiException.class)
			.extracting(exception -> ((KnowledgeApiException) exception).code())
			.isEqualTo("knowledge_not_found");
	}

	@Test
	void serializesConcurrentKnowledgeBaseCreationAtTheAccountCap() throws Exception {
		UUID accountId = createAccount("knowledge-base-race");
		for (int index = 0; index < KnowledgeLimits.MAX_KNOWLEDGE_BASES_PER_ACCOUNT - 1; index++) {
			knowledge.create(accountId, "seed-" + index);
		}
		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			CyclicBarrier barrier = new CyclicBarrier(2);
			Callable<Object> first = () -> createOutcome(accountId, barrier, "first");
			Callable<Object> second = () -> createOutcome(accountId, barrier, "second");
			List<Future<Object>> results = executor.invokeAll(List.of(first, second), 20,
					TimeUnit.SECONDS);
			int successes = 0;
			int limitFailures = 0;
			for (Future<Object> result : results) {
				Object outcome = result.get();
				if (outcome instanceof KnowledgeBaseView) {
					successes++;
				}
				else if ("knowledge_base_limit".equals(outcome)) {
					limitFailures++;
				}
			}
			assertThat(successes).isEqualTo(1);
			assertThat(limitFailures).isEqualTo(1);
		}
		finally {
			executor.shutdownNow();
		}
		assertThat(jdbc.sql("select count(*) from knowledge_base where account_id = :id")
			.param("id", accountId)
			.query(Long.class)
			.single()).isEqualTo(KnowledgeLimits.MAX_KNOWLEDGE_BASES_PER_ACCOUNT);
	}

	@Test
	void globalKnowledgeBaseCapIsSerializedAcrossAccounts() throws Exception {
		jdbc.sql("""
				insert into account
					(id, username, password_hash, enabled, session_version, created_at, updated_at)
				select md5('global-account-' || i)::uuid, 'global-account-' || i, 'synthetic',
					true, 0, now(), now()
				from generate_series(1, 100) i
				""").update();
		jdbc.sql("""
				insert into knowledge_base (id, account_id, name, created_at, updated_at)
				select md5('global-base-' || i)::uuid,
					md5('global-account-' || ((i - 1) / 10 + 1))::uuid,
					'global-base-' || i, now(), now()
				from generate_series(1, 999) i
				""").update();
		UUID firstAccount = createAccount("global-race-a");
		UUID secondAccount = createAccount("global-race-b");
		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			CyclicBarrier barrier = new CyclicBarrier(2);
			Future<Object> first = executor.submit(() -> createOutcome(firstAccount, barrier, "a"));
			Future<Object> second = executor.submit(() -> createOutcome(secondAccount, barrier, "b"));
			Object firstOutcome = first.get(20, TimeUnit.SECONDS);
			Object secondOutcome = second.get(20, TimeUnit.SECONDS);
			int successes = (firstOutcome instanceof KnowledgeBaseView ? 1 : 0)
					+ (secondOutcome instanceof KnowledgeBaseView ? 1 : 0);
			int limitFailures = ("global_knowledge_base_limit".equals(firstOutcome) ? 1 : 0)
					+ ("global_knowledge_base_limit".equals(secondOutcome) ? 1 : 0);
			assertThat(successes).isEqualTo(1);
			assertThat(limitFailures).isEqualTo(1);
		}
		finally {
			executor.shutdownNow();
		}
		assertThat(jdbc.sql("select count(*) from knowledge_base")
			.query(Long.class)
			.single()).isEqualTo(KnowledgeLimits.MAX_KNOWLEDGE_BASES_GLOBAL);
	}

	private Object createOutcome(UUID accountId, CyclicBarrier barrier, String name)
			throws Exception {
		barrier.await(10, TimeUnit.SECONDS);
		try {
			return knowledge.create(accountId, name);
		}
		catch (KnowledgeApiException exception) {
			return exception.code();
		}
	}

}
