package dev.ragent.next.application;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import dev.ragent.next.chat.ChatRunRevocationService;
import dev.ragent.next.identity.AccountLifecycleService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Coordinates account revocation with Chat-owned active Run cancellation in
 * one database transaction. Identity never writes Chat tables.
 */
@Service
public class AccountChatCoordinator {

	private final AccountLifecycleService accounts;
	private final ChatRunRevocationService runs;
	private final TransactionTemplate transaction;
	private final Clock clock;

	public AccountChatCoordinator(AccountLifecycleService accounts, ChatRunRevocationService runs,
			PlatformTransactionManager transactionManager, Clock clock) {
		this.accounts = accounts;
		this.runs = runs;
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
			Instant now = clock.instant();
			Optional<UUID> accountId = passwordHash == null
					? accounts.disable(username, now)
					: accounts.resetPassword(username, passwordHash, now);
			if (accountId.isEmpty()) {
				return false;
			}
			runs.cancelRunningRuns(accountId.get(), failureCode, now);
			return true;
		}));
	}

}
