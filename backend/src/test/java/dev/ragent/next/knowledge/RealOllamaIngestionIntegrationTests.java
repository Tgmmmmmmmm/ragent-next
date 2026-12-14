package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@EnabledIfEnvironmentVariable(named = "RAGENT_OLLAMA_INGESTION_URL", matches = ".+")
class RealOllamaIngestionIntegrationTests extends KnowledgeIntegrationTest {

	private static final String MODEL = "qwen3-embedding:0.6b";
	private static final String DIGEST =
			"ac6da0dfba84a81fdbfbaf330198c33cd77c4cdfc53e8bc50eb581914a15621d";

	@DynamicPropertySource
	static void ollamaProperties(DynamicPropertyRegistry registry) {
		String url = System.getenv("RAGENT_OLLAMA_INGESTION_URL");
		registry.add("app.knowledge.embedding.mode", () -> "ollama");
		registry.add("app.knowledge.embedding.base-url", () -> url);
		registry.add("app.knowledge.embedding.model", () -> MODEL);
		registry.add("app.knowledge.embedding.model-digest", () -> DIGEST);
		registry.add("app.knowledge.embedding.dimension", () -> 1024);
		registry.add("app.knowledge.embedding.timeout", () -> "30s");
		registry.add("app.knowledge.embedding.batch-size", () -> 4);
	}

	@Test
	void completesRealIngestionAndReleasesCapacity() throws Exception {
		UUID accountId = createAccount("knowledge-real-ollama-success");
		UUID knowledgeBaseId = knowledge.create(accountId, "Juniper observatory").id();
		long started = System.nanoTime();

		DocumentView uploaded = knowledge.upload(accountId, knowledgeBaseId,
				"juniper-observatory.md",
				syntheticGuide().getBytes(StandardCharsets.UTF_8));
		DocumentView ready = awaitVersion(accountId, knowledgeBaseId, uploaded.id(),
				"READY", Duration.ofSeconds(120));
		long elapsedMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();
		awaitWorkerExit();

		assertThat(ready.activeVersionId()).isNotNull();
		assertThat(ready.failureCode()).isNull();
		long chunkCount = jdbc.sql("""
				select count(*) from knowledge_chunk where version_id = :versionId
				""")
			.param("versionId", ready.activeVersionId())
			.query(Long.class)
			.single();
		assertThat(chunkCount).isPositive();
		assertThat(jdbc.sql("""
				select embedding_model from knowledge_document_version where id = :versionId
				""")
			.param("versionId", ready.activeVersionId())
			.query(String.class)
			.single()).isEqualTo(MODEL);
		assertThat(jdbc.sql("""
				select vector_dims(embedding) from knowledge_chunk
				where version_id = :versionId order by chunk_index limit 1
				""")
			.param("versionId", ready.activeVersionId())
			.query(Integer.class)
			.single()).isEqualTo(1024);

		DocumentView probe = knowledge.upload(accountId, knowledgeBaseId, "capacity-probe.txt",
				"Synthetic capacity probe after real Ollama completion."
					.getBytes(StandardCharsets.UTF_8));
		awaitVersion(accountId, knowledgeBaseId, probe.id(), "READY", Duration.ofSeconds(120));
		awaitWorkerExit();
		System.out.printf("REAL_OLLAMA_INGESTION successMillis=%d chunks=%d capacityReleased=true%n",
				elapsedMillis, chunkCount);
	}

	@Test
	void realEmbeddingFailureReachesFailedAndReleasesCapacity() throws Exception {
		UUID accountId = createAccount("knowledge-real-ollama-failure");
		UUID knowledgeBaseId = knowledge.create(accountId, "Juniper failure lab").id();
		jdbc.sql("""
				create function reject_real_ollama_chunk() returns trigger language plpgsql as $$
				begin
				    raise exception 'synthetic real Ollama activation failure';
				end;
				$$;
				""").update();
		jdbc.sql("""
				create trigger reject_real_ollama_chunk before insert on knowledge_chunk
				for each row execute function reject_real_ollama_chunk()
				""").update();
		long started = System.nanoTime();
		try {
			DocumentView uploaded = knowledge.upload(accountId, knowledgeBaseId,
					"failure.md", syntheticGuide().getBytes(StandardCharsets.UTF_8));
			DocumentView failed = awaitVersion(accountId, knowledgeBaseId, uploaded.id(),
					"FAILED", Duration.ofSeconds(120));
			long elapsedMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();
			awaitWorkerExit();

			assertThat(failed.status()).isEqualTo("FAILED");
			assertThat(failed.activeVersionId()).isNull();
			assertThat(failed.failureCode()).isEqualTo("ingestion_failed");
			System.out.printf(
					"REAL_OLLAMA_INGESTION failedActivationMillis=%d terminal=FAILED capacityReleased=true%n",
					elapsedMillis);
		}
		finally {
			jdbc.sql("drop trigger if exists reject_real_ollama_chunk on knowledge_chunk").update();
			jdbc.sql("drop function if exists reject_real_ollama_chunk()").update();
		}

		DocumentView probe = knowledge.upload(accountId, knowledgeBaseId, "recovery-probe.md",
				"Synthetic probe after terminal real Ollama ingestion failure."
					.getBytes(StandardCharsets.UTF_8));
		awaitVersion(accountId, knowledgeBaseId, probe.id(), "READY", Duration.ofSeconds(120));
		awaitWorkerExit();
	}

	private DocumentView awaitVersion(UUID accountId, UUID knowledgeBaseId, UUID documentId,
			String expectedStatus, Duration timeout) throws InterruptedException {
		Instant deadline = Instant.now().plus(timeout);
		DocumentView latest = null;
		while (Instant.now().isBefore(deadline)) {
			latest = knowledge.document(accountId, knowledgeBaseId, documentId);
			if (expectedStatus.equals(latest.versionStatus())) {
				return latest;
			}
			Thread.sleep(50);
		}
		throw new AssertionError("Document version did not reach " + expectedStatus + ": "
				+ latest);
	}

	private void awaitWorkerExit() throws InterruptedException {
		Instant deadline = Instant.now().plusSeconds(5);
		while (ingestion.hasRunningIngestion() && Instant.now().isBefore(deadline)) {
			Thread.sleep(25);
		}
		assertThat(ingestion.hasRunningIngestion()).isFalse();
	}

	private static String syntheticGuide() {
		StringBuilder guide = new StringBuilder(
				"# Juniper Observatory Synthetic Operations Guide\n\n");
		for (int section = 1; section <= 10; section++) {
			guide.append("Section ").append(section)
				.append(": The Juniper annex uses badge color J").append(section)
				.append(" and stores calibration lenses in cabinet ").append(40 + section)
				.append(". Night-shift observers log weather at minute ").append(section * 7)
				.append(", verify the amber beacon, and record the telescope tilt in ledger ")
				.append(100 + section)
				.append(". Synthetic maintenance crews answer on radio channel ")
				.append(20 + section)
				.append(". These instructions are fictional and apply only to this isolated test.")
				.append("\n\n");
		}
		return guide.toString();
	}
}
