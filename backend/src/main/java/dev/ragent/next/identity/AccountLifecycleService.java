package dev.ragent.next.identity;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class AccountLifecycleService {

	private final JdbcClient jdbc;

	public AccountLifecycleService(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	public Optional<UUID> disable(String username, Instant now) {
		Optional<UUID> accountId = lockAccount(username);
		accountId.ifPresent(id -> jdbc.sql("""
				update account
				set enabled = false,
					session_version = session_version + 1,
					updated_at = :now
				where id = :id
				""")
			.param("now", Timestamp.from(now))
			.param("id", id)
			.update());
		return accountId;
	}

	public Optional<UUID> resetPassword(String username, String passwordHash, Instant now) {
		Optional<UUID> accountId = lockAccount(username);
		accountId.ifPresent(id -> jdbc.sql("""
				update account
				set password_hash = :passwordHash,
					session_version = session_version + 1,
					updated_at = :now
				where id = :id
				""")
			.param("passwordHash", passwordHash)
			.param("now", Timestamp.from(now))
			.param("id", id)
			.update());
		return accountId;
	}

	private Optional<UUID> lockAccount(String username) {
		return jdbc.sql("select id from account where username = :username for update")
			.param("username", username)
			.query(UUID.class)
			.optional();
	}

}
