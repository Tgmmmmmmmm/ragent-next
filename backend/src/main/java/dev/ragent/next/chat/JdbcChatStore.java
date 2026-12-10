package dev.ragent.next.chat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class JdbcChatStore implements ChatStore {

	private static final String NEW_CHAT_TITLE = "New chat";
	private static final int MAX_TITLE_CODE_POINTS = 40;

	private final JdbcClient jdbc;
	private final TransactionTemplate transaction;
	private final ChatProperties properties;
	private final Clock clock;

	public JdbcChatStore(JdbcClient jdbc, PlatformTransactionManager transactionManager,
			ChatProperties properties, Clock clock) {
		this.jdbc = jdbc;
		this.transaction = new TransactionTemplate(transactionManager);
		this.properties = properties;
		this.clock = clock;
	}

	@Override
	public AcceptedRun accept(UUID accountId, int accountVersion, UUID conversationId, UUID runId,
			boolean startsConversation, String message) {
		return Objects.requireNonNull(transaction.execute(status -> acceptInTransaction(accountId,
				accountVersion, conversationId, runId, startsConversation, message)));
	}

	private AcceptedRun acceptInTransaction(UUID accountId, int accountVersion, UUID conversationId,
			UUID runId, boolean startsConversation, String message) {
		ChatDatabase.lockAdmission(jdbc);
		Instant now = clock.instant();
		String fingerprint = fingerprint(message, startsConversation);
		AccountRow account = lockAccount(accountId)
			.filter(row -> row.enabled() && row.sessionVersion() == accountVersion)
			.orElseThrow(() -> ChatApiException.accountRevoked(runId));

		Optional<ExistingRun> existing = jdbc.sql("""
				select conversation_id, account_id, request_fingerprint, status
				from chat_run
				where id = :runId
				""")
			.param("runId", runId)
			.query((rs, row) -> new ExistingRun(rs.getObject("conversation_id", UUID.class),
					rs.getObject("account_id", UUID.class), rs.getString("request_fingerprint"),
					RunStatus.valueOf(rs.getString("status"))))
			.optional();
		if (existing.isPresent()) {
			ExistingRun run = existing.get();
			if (!accountId.equals(run.accountId()) || !conversationId.equals(run.conversationId())) {
				throw ChatApiException.runNotFound(runId);
			}
			if (run.fingerprint().equals(fingerprint)) {
				throw ChatApiException.duplicateRun(runId, run.status());
			}
			throw ChatApiException.idempotencyConflict(runId, run.status());
		}

		Optional<ConversationRow> conversation = jdbc.sql("""
				select id, account_id, history_code_points, deleted_at
				from conversation
				where id = :conversationId
				for update
				""")
			.param("conversationId", conversationId)
			.query((rs, row) -> new ConversationRow(rs.getObject("id", UUID.class),
					rs.getObject("account_id", UUID.class), rs.getInt("history_code_points"),
					rs.getTimestamp("deleted_at") == null ? null
							: rs.getTimestamp("deleted_at").toInstant()))
			.optional();
		if (conversation.isPresent()
				&& (!accountId.equals(conversation.get().accountId())
						|| conversation.get().deletedAt() != null)) {
			throw ChatApiException.notFound(runId);
		}

		boolean conversationCreated = false;
		if (conversation.isEmpty()) {
			if (!startsConversation) {
				throw ChatApiException.notFound(runId);
			}
			int conversations = count("select count(*) from conversation where deleted_at is null");
			if (conversations >= properties.maxConversations()) {
				throw ChatApiException.capacity("The conversation limit is exhausted.", runId);
			}
			jdbc.sql("""
					insert into conversation
						(id, account_id, title, history_code_points, created_at, updated_at)
					values (:id, :accountId, :title, 0, :now, :now)
					""")
				.param("id", conversationId)
				.param("accountId", accountId)
				.param("title", NEW_CHAT_TITLE)
				.param("now", Timestamp.from(now))
				.update();
			conversationCreated = true;
		}
		else {
			if (startsConversation) {
				throw ChatApiException.idempotencyConflict(runId, null);
			}
			int projectedHistory = conversation.get().historyCodePoints()
					+ message.codePointCount(0, message.length())
					+ properties.maxOutputCodePoints();
			if (projectedHistory > properties.maxHistoryCodePoints()) {
				throw ChatApiException.conflict("history_limit",
						"This conversation has reached its successful history text limit.", runId, null);
			}
		}

		boolean busy = jdbc.sql("""
				select exists (
					select 1 from chat_run
					where conversation_id = :conversationId
						and (status = 'RUNNING'
							or (worker_exited_at is null and recovered_at is null))
				)
				""")
			.param("conversationId", conversationId)
			.query(Boolean.class)
			.single();
		if (busy) {
			throw ChatApiException.conflict("conversation_busy",
					"The conversation is already generating a response.", runId, RunStatus.RUNNING);
		}

		int turns = count("select count(*) from chat_turn where conversation_id = :conversationId",
				"conversationId", conversationId);
		if (turns >= properties.maxTurnsPerConversation()) {
			throw ChatApiException.conflict("turn_limit",
					"This conversation has reached its successful turn limit.", runId, null);
		}
		int runs = count("select count(*) from chat_run where conversation_id = :conversationId",
				"conversationId", conversationId);
		if (runs >= properties.maxRunsPerConversation()) {
			throw ChatApiException.conflict("run_limit",
					"This conversation has reached its Run limit.", runId, null);
		}
		int globalRuns = count("select count(*) from chat_run");
		if (globalRuns >= properties.maxGlobalRuns()) {
			throw ChatApiException.capacity("The global Run limit is exhausted.", runId);
		}
		int globalTurns = count("select count(*) from chat_turn");
		int runningRuns = count("select count(*) from chat_run where status = 'RUNNING'");
		if (globalTurns + runningRuns >= properties.maxGlobalTurns()) {
			throw ChatApiException.capacity("The global successful turn limit is exhausted.", runId);
		}

		jdbc.sql("""
				insert into chat_run
					(id, conversation_id, account_id, account_version, request_fingerprint,
						status, started_at)
				values (:id, :conversationId, :accountId, :accountVersion, :fingerprint,
					'RUNNING', :now)
				""")
			.param("id", runId)
			.param("conversationId", conversationId)
			.param("accountId", accountId)
			.param("accountVersion", account.sessionVersion())
			.param("fingerprint", fingerprint)
			.param("now", Timestamp.from(now))
			.update();
		jdbc.sql("update conversation set updated_at = :now where id = :conversationId")
			.param("now", Timestamp.from(now))
			.param("conversationId", conversationId)
			.update();

		List<TurnRecord> history = jdbc.sql("""
				select user_message, assistant_message
				from chat_turn
				where conversation_id = :conversationId
				order by sequence asc
				""")
			.param("conversationId", conversationId)
			.query((rs, row) -> new TurnRecord(rs.getString("user_message"),
					rs.getString("assistant_message")))
			.list();
		return new AcceptedRun(accountId, conversationId, runId, message, List.copyOf(history), now,
				conversationCreated, account.sessionVersion());
	}

	@Override
	public void rollback(AcceptedRun acceptedRun) {
		transaction.executeWithoutResult(status -> {
			int deleted = jdbc.sql("""
					delete from chat_run
					where id = :runId
						and conversation_id = :conversationId
						and account_id = :accountId
						and status = 'RUNNING'
						and worker_exited_at is null
					""")
				.param("runId", acceptedRun.runId())
				.param("conversationId", acceptedRun.conversationId())
				.param("accountId", acceptedRun.accountId())
				.update();
			if (deleted == 1 && acceptedRun.conversationCreated()) {
				jdbc.sql("""
						delete from conversation c
						where c.id = :conversationId
							and not exists (select 1 from chat_run r where r.conversation_id = c.id)
							and not exists (select 1 from chat_turn t where t.conversation_id = c.id)
						""")
					.param("conversationId", acceptedRun.conversationId())
					.update();
			}
		});
	}

	@Override
	public boolean succeed(AcceptedRun acceptedRun, String assistantMessage) {
		return Boolean.TRUE.equals(transaction.execute(status -> {
			Instant now = clock.instant();
			Optional<AccountRow> account = lockAccount(acceptedRun.accountId());
			if (account.isEmpty() || !account.get().enabled()
					|| account.get().sessionVersion() != acceptedRun.accountVersion()) {
				cancelRunningInTransaction(acceptedRun, "account_revoked", now);
				return false;
			}
			Optional<ConversationRow> conversation = jdbc.sql("""
					select id, account_id, history_code_points, deleted_at
					from conversation
					where id = :conversationId
						and account_id = :accountId
					for update
					""")
				.param("conversationId", acceptedRun.conversationId())
				.param("accountId", acceptedRun.accountId())
				.query((rs, row) -> new ConversationRow(rs.getObject("id", UUID.class),
						rs.getObject("account_id", UUID.class), rs.getInt("history_code_points"),
						rs.getTimestamp("deleted_at") == null ? null
								: rs.getTimestamp("deleted_at").toInstant()))
				.optional();
			if (conversation.isEmpty() || conversation.get().deletedAt() != null) {
				cancelRunningInTransaction(acceptedRun, "conversation_deleted", now);
				return false;
			}
			int updated = jdbc.sql("""
					update chat_run
					set status = 'SUCCEEDED', ended_at = :now
					where id = :runId
						and conversation_id = :conversationId
						and account_id = :accountId
						and status = 'RUNNING'
					""")
				.param("now", Timestamp.from(now))
				.param("runId", acceptedRun.runId())
				.param("conversationId", acceptedRun.conversationId())
				.param("accountId", acceptedRun.accountId())
				.update();
			if (updated != 1) {
				return false;
			}
			int sequence = jdbc.sql("""
					select coalesce(max(sequence), 0) + 1
					from chat_turn
					where conversation_id = :conversationId
					""")
				.param("conversationId", acceptedRun.conversationId())
				.query(Integer.class)
				.single();
			int inserted = jdbc.sql("""
					insert into chat_turn
						(conversation_id, run_id, sequence, user_message, assistant_message, created_at)
					values (:conversationId, :runId, :sequence, :userMessage, :assistantMessage, :now)
					on conflict do nothing
					""")
				.param("conversationId", acceptedRun.conversationId())
				.param("runId", acceptedRun.runId())
				.param("sequence", sequence)
				.param("userMessage", acceptedRun.message())
				.param("assistantMessage", assistantMessage)
				.param("now", Timestamp.from(now))
				.update();
			if (inserted != 1) {
				status.setRollbackOnly();
				return false;
			}
			int added = acceptedRun.message().codePointCount(0, acceptedRun.message().length())
					+ assistantMessage.codePointCount(0, assistantMessage.length());
			int conversationUpdated = jdbc.sql("""
					update conversation
					set history_code_points = history_code_points + :added,
						title = case when title = :newChat then :title else title end,
						updated_at = :now
					where id = :conversationId
					""")
				.param("added", added)
				.param("newChat", NEW_CHAT_TITLE)
				.param("title", titleFor(acceptedRun.message()))
				.param("now", Timestamp.from(now))
				.param("conversationId", acceptedRun.conversationId())
				.update();
			if (conversationUpdated != 1) {
				status.setRollbackOnly();
				return false;
			}
			return true;
		}));
	}

	@Override
	public boolean fail(AcceptedRun acceptedRun, String failureCode) {
		int updated = jdbc.sql("""
				update chat_run
				set status = 'FAILED', failure_code = :failureCode, ended_at = :now
				where id = :runId
					and conversation_id = :conversationId
					and account_id = :accountId
					and status = 'RUNNING'
				""")
			.param("failureCode", failureCode)
			.param("now", Timestamp.from(clock.instant()))
			.param("runId", acceptedRun.runId())
			.param("conversationId", acceptedRun.conversationId())
			.param("accountId", acceptedRun.accountId())
			.update();
		return updated == 1;
	}

	@Override
	public Optional<RunStatus> cancel(UUID accountId, UUID conversationId, UUID runId) {
		return cancelInternal(accountId, conversationId, runId, "client_cancelled");
	}

	@Override
	public boolean cancelForDisconnect(AcceptedRun acceptedRun) {
		return cancelInternal(acceptedRun.accountId(), acceptedRun.conversationId(), acceptedRun.runId(),
				"client_disconnected").filter(status -> status == RunStatus.CANCELLED).isPresent();
	}

	private Optional<RunStatus> cancelInternal(UUID accountId, UUID conversationId, UUID runId,
			String failureCode) {
		return transaction.execute(status -> {
			Optional<RunStatus> existing = jdbc.sql("""
					select status
					from chat_run
					where id = :runId
						and conversation_id = :conversationId
						and account_id = :accountId
					for update
					""")
				.param("runId", runId)
				.param("conversationId", conversationId)
				.param("accountId", accountId)
				.query(RunStatus.class)
				.optional();
			if (existing.isEmpty()) {
				return Optional.<RunStatus>empty();
			}
			if (existing.get() == RunStatus.RUNNING) {
				jdbc.sql("""
						update chat_run
						set status = 'CANCELLED', failure_code = :failureCode, ended_at = :now
						where id = :runId
						""")
					.param("failureCode", failureCode)
					.param("now", Timestamp.from(clock.instant()))
					.param("runId", runId)
					.update();
				return Optional.of(RunStatus.CANCELLED);
			}
			if (existing.get() == RunStatus.FAILED && failureCode.equals("client_cancelled")) {
				return existing;
			}
			return existing;
		});
	}

	@Override
	public boolean isRunning(AcceptedRun acceptedRun) {
		return isRunning(acceptedRun.accountId(), acceptedRun.conversationId(), acceptedRun.runId());
	}

	@Override
	public boolean isRunning(UUID accountId, UUID conversationId, UUID runId) {
		return jdbc.sql("""
				select r.status = 'RUNNING'
					and a.enabled
					and a.session_version = r.account_version
				from chat_run r
				join account a on a.id = r.account_id
				where r.id = :runId
					and r.conversation_id = :conversationId
					and r.account_id = :accountId
				""")
			.param("runId", runId)
			.param("conversationId", conversationId)
			.param("accountId", accountId)
			.query(Boolean.class)
			.optional()
			.orElse(false);
	}

	@Override
	public void workerExited(AcceptedRun acceptedRun) {
		jdbc.sql("""
				update chat_run
				set worker_exited_at = coalesce(worker_exited_at, :now)
				where id = :runId
					and conversation_id = :conversationId
					and account_id = :accountId
					and status <> 'RUNNING'
				""")
			.param("now", Timestamp.from(clock.instant()))
			.param("runId", acceptedRun.runId())
			.param("conversationId", acceptedRun.conversationId())
			.param("accountId", acceptedRun.accountId())
			.update();
	}

	@Override
	public Optional<RunStatus> status(UUID accountId, UUID conversationId, UUID runId) {
		return jdbc.sql("""
				select status
				from chat_run
				where id = :runId
					and conversation_id = :conversationId
					and account_id = :accountId
				""")
			.param("runId", runId)
			.param("conversationId", conversationId)
			.param("accountId", accountId)
			.query(RunStatus.class)
			.optional();
	}

	@Override
	public Optional<RunTerminal> terminal(UUID accountId, UUID conversationId, UUID runId) {
		return jdbc.sql("""
				select status, failure_code
				from chat_run
				where id = :runId
					and conversation_id = :conversationId
					and account_id = :accountId
					and status <> 'RUNNING'
				""")
			.param("runId", runId)
			.param("conversationId", conversationId)
			.param("accountId", accountId)
			.query((rs, row) -> new RunTerminal(RunStatus.valueOf(rs.getString("status")),
					rs.getString("failure_code")))
			.optional();
	}

	@Override
	public Optional<List<TurnRecord>> history(UUID accountId, UUID conversationId) {
		boolean exists = jdbc.sql("""
				select exists (
					select 1 from conversation
					where id = :conversationId
						and account_id = :accountId
						and deleted_at is null
				)
				""")
			.param("conversationId", conversationId)
			.param("accountId", accountId)
			.query(Boolean.class)
			.single();
		if (!exists) {
			return Optional.empty();
		}
		List<TurnRecord> history = jdbc.sql("""
				select user_message, assistant_message
				from chat_turn
				where conversation_id = :conversationId
				order by sequence asc
				""")
			.param("conversationId", conversationId)
			.query((rs, row) -> new TurnRecord(rs.getString("user_message"),
					rs.getString("assistant_message")))
			.list();
		return Optional.of(List.copyOf(history));
	}

	@Override
	public boolean hasActiveExecution(UUID accountId, UUID conversationId) {
		return jdbc.sql("""
				select exists (
					select 1 from chat_run
					where conversation_id = :conversationId
						and account_id = :accountId
						and (status = 'RUNNING'
							or (worker_exited_at is null and recovered_at is null))
				)
				""")
			.param("conversationId", conversationId)
			.param("accountId", accountId)
			.query(Boolean.class)
			.single();
	}

	@Override
	public int conversationCount() {
		return count("select count(*) from conversation where deleted_at is null");
	}

	private int count(String sql, Object... arguments) {
		var spec = jdbc.sql(sql);
		for (int index = 0; index < arguments.length; index += 2) {
			spec = spec.param((String) arguments[index], arguments[index + 1]);
		}
		return spec.query(Integer.class).single();
	}

	private String fingerprint(String message, boolean startsConversation) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			digest.update((byte) (startsConversation ? '1' : '0'));
			digest.update((byte) 0);
			digest.update(message.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(digest.digest());
		}
		catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException("SHA-256 is not available", exception);
		}
	}

	private Optional<AccountRow> lockAccount(UUID accountId) {
		return jdbc.sql("""
				select enabled, session_version
				from account
				where id = :accountId
				for update
				""")
			.param("accountId", accountId)
			.query((rs, row) -> new AccountRow(rs.getBoolean("enabled"),
					rs.getInt("session_version")))
			.optional();
	}

	private void cancelRunningInTransaction(AcceptedRun run, String failureCode, Instant now) {
		jdbc.sql("""
				update chat_run
				set status = 'CANCELLED', failure_code = :failureCode, ended_at = :now
				where id = :runId
					and conversation_id = :conversationId
					and account_id = :accountId
					and status = 'RUNNING'
				""")
			.param("failureCode", failureCode)
			.param("now", Timestamp.from(now))
			.param("runId", run.runId())
			.param("conversationId", run.conversationId())
			.param("accountId", run.accountId())
			.update();
	}

	private String titleFor(String message) {
		String normalized = message.replaceAll("\\s+", " ").strip();
		int codePoints = normalized.codePointCount(0, normalized.length());
		String title = codePoints <= MAX_TITLE_CODE_POINTS ? normalized
				: normalized.substring(0, normalized.offsetByCodePoints(0, MAX_TITLE_CODE_POINTS));
		return title.isBlank() ? NEW_CHAT_TITLE : title;
	}

	private record ExistingRun(UUID conversationId, UUID accountId, String fingerprint, RunStatus status) {
	}

	private record ConversationRow(UUID id, UUID accountId, int historyCodePoints, Instant deletedAt) {
	}

	private record AccountRow(boolean enabled, int sessionVersion) {
	}

}
