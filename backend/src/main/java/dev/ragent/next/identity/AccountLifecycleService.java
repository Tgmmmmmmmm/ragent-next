package dev.ragent.next.identity;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class AccountLifecycleService {

	private final JdbcClient jdbc;
	private final TransactionTemplate transaction;
	private final Clock clock;

	public AccountLifecycleService(JdbcClient jdbc, PlatformTransactionManager transactionManager,
			Clock clock) {
		this.jdbc = jdbc;
		this.transaction = new TransactionTemplate(transactionManager);
		this.clock = clock;
	}

	public boolean disable(String username) {
		return revoke(username, null, "account_disabled");
	}

	public boolean resetPassword(String username, String passwordHash) {
		return revoke(username, passwordHash, "credentials_reset");
	}

	private boolean revoke(String username, String passwordHash, String failureCode) {
		return Boolean.TRUE.equals(transaction.execute(status -> {
			Optional<UUID> accountId = jdbc.sql("""
					select id from account where username = :username for update
					""")
				.param("username", username)
				.query(UUID.class)
				.optional();
			if (accountId.isEmpty()) {
				return false;
			}
			Timestamp now = Timestamp.from(clock.instant());
			if (passwordHash == null) {
				jdbc.sql("""
						update account
						set enabled = false,
							session_version = session_version + 1,
							updated_at = :now
						where id = :id
						""")
					.param("now", now)
					.param("id", accountId.get())
					.update();
			}
			else {
				jdbc.sql("""
						update account
						set password_hash = :passwordHash,
							session_version = session_version + 1,
							updated_at = :now
						where id = :id
						""")
					.param("passwordHash", passwordHash)
					.param("now", now)
					.param("id", accountId.get())
					.update();
			}
			jdbc.sql("""
					update chat_run
					set status = 'CANCELLED', failure_code = :failureCode, ended_at = :now
					where account_id = :accountId and status = 'RUNNING'
					""")
				.param("failureCode", failureCode)
				.param("now", now)
				.param("accountId", accountId.get())
				.update();
			return true;
		}));
	}

}
