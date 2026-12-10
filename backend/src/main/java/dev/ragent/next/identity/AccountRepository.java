package dev.ragent.next.identity;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AccountRepository {

	private final JdbcClient jdbc;

	public AccountRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	public Optional<AccountRecord> findByUsername(String username) {
		return jdbc.sql("""
				select id, username, password_hash, enabled, session_version
				from account
				where username = :username
				""")
			.param("username", username)
			.query((rs, row) -> new AccountRecord(rs.getObject("id", UUID.class),
					rs.getString("username"), rs.getString("password_hash"), rs.getBoolean("enabled"),
					rs.getInt("session_version")))
			.optional();
	}

	public Optional<AccountRecord> findById(UUID id) {
		return jdbc.sql("""
				select id, username, password_hash, enabled, session_version
				from account
				where id = :id
				""")
			.param("id", id)
			.query((rs, row) -> new AccountRecord(rs.getObject("id", UUID.class),
					rs.getString("username"), rs.getString("password_hash"), rs.getBoolean("enabled"),
					rs.getInt("session_version")))
			.optional();
	}

	public void create(UUID id, String username, String passwordHash, Instant now) {
		jdbc.sql("""
				insert into account (id, username, password_hash, enabled, created_at, updated_at)
				values (:id, :username, :passwordHash, true, :now, :now)
				""")
			.param("id", id)
			.param("username", username)
			.param("passwordHash", passwordHash)
			.param("now", Timestamp.from(now))
			.update();
	}

}
