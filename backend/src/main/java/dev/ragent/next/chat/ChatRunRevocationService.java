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

}
