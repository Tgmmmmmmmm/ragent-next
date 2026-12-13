package dev.ragent.next.knowledge;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import dev.ragent.next.chat.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc
abstract class KnowledgeIntegrationTest extends PostgresIntegrationTest {

	static final String PASSWORD = "synthetic-knowledge-password";

	@Autowired
	protected MockMvc mockMvc;

	@Autowired
	protected ObjectMapper objectMapper;

	@Autowired
	protected PasswordEncoder passwordEncoder;

	@Autowired
	protected KnowledgeService knowledge;

	@Autowired
	protected KnowledgeIngestionService ingestion;

	@BeforeEach
	void resetDatabase() throws InterruptedException {
		long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
		while (ingestion.hasRunningIngestion() && System.nanoTime() < deadline) {
			Thread.sleep(25);
		}
		if (ingestion.hasRunningIngestion()) {
			throw new AssertionError("Knowledge ingestion did not stop before test reset");
		}
		jdbc.sql("""
				truncate table knowledge_chunk, knowledge_document_version, knowledge_document, knowledge_base,
					model_attempt, chat_turn_citation, chat_turn, chat_run, conversation
				""").update();
		jdbc.sql("delete from account where username like 'knowledge-%'").update();
	}

	protected UUID createAccount(String username) {
		UUID id = UUID.randomUUID();
		Instant now = Instant.now();
		jdbc.sql("""
				insert into account
					(id, username, password_hash, enabled, session_version, created_at, updated_at)
				values (:id, :username, :hash, true, 0, :now, :now)
				""")
			.param("id", id)
			.param("username", username)
			.param("hash", passwordEncoder.encode(PASSWORD))
			.param("now", Timestamp.from(now))
			.update();
		return id;
	}

}
