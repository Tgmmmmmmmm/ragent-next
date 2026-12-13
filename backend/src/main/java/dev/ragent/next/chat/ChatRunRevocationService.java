package dev.ragent.next.chat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class ChatRunRevocationService {

	private final JdbcClient jdbc;

	public ChatRunRevocationService(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	public int cancelRunningRuns(UUID accountId, String failureCode, Instant now) {
		return jdbc.sql("""
				update chat_run
				set status = 'CANCELLED', failure_code = :failureCode, ended_at = :now
				where account_id = :accountId and status = 'RUNNING'
				""")
			.param("failureCode", failureCode)
			.param("now", Timestamp.from(now))
			.param("accountId", accountId)
			.update();
	}

	public int cancelRunningRagRuns(UUID accountId, UUID knowledgeBaseId, String failureCode,
			Instant now) {
		return jdbc.sql("""
				update chat_run r
				set status = 'CANCELLED', failure_code = :failureCode, ended_at = :now
				from conversation c
				where r.conversation_id = c.id
					and r.account_id = :accountId
					and r.status = 'RUNNING'
					and c.account_id = :accountId
					and c.purpose = 'RAG'
					and c.knowledge_base_id = :knowledgeBaseId
				""")
			.param("failureCode", failureCode)
			.param("now", Timestamp.from(now))
			.param("accountId", accountId)
			.param("knowledgeBaseId", knowledgeBaseId)
			.update();
	}

}
