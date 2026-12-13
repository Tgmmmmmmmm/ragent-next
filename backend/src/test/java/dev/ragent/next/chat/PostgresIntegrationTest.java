package dev.ragent.next.chat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

public abstract class PostgresIntegrationTest {

	static final UUID TEST_ACCOUNT_ID = UUID.fromString("00000000-0000-4000-8000-000000000001");
	static final String TEST_USERNAME = "tester";
	static final String TEST_PASSWORD_HASH =
			"$2a$10$ug6m/pRKMd2UfTLivmF.2.tzMrltHB7o9NuvGuFbu7nJbPeaOF2Y6";

	@Autowired
	protected JdbcClient jdbc;

	@DynamicPropertySource
	static void databaseProperties(DynamicPropertyRegistry registry) {
		PostgresTestSupport.register(registry);
	}

	@BeforeEach
	void ensureTestAccount() {
		jdbc.sql("""
				truncate table knowledge_chunk, knowledge_document_version, knowledge_document, knowledge_base,
					model_attempt, chat_turn_citation, chat_turn, chat_run, conversation
				""").update();
		jdbc.sql("delete from account where id <> :id")
			.param("id", TEST_ACCOUNT_ID)
			.update();
		jdbc.sql("""
				insert into account (id, username, password_hash, enabled, created_at, updated_at)
				values (:id, :username, :hash, true, :now, :now)
				on conflict (id) do update
				set username = excluded.username,
					password_hash = excluded.password_hash,
					enabled = true,
					session_version = 0,
					updated_at = excluded.updated_at
				""")
			.param("id", TEST_ACCOUNT_ID)
			.param("username", TEST_USERNAME)
			.param("hash", TEST_PASSWORD_HASH)
			.param("now", Timestamp.from(Instant.now()))
			.update();
	}

}
