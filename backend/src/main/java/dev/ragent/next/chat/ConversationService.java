package dev.ragent.next.chat;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ConversationService {

	private static final int MAX_PAGE_SIZE = 50;
	private static final int MAX_PAGE = 100_000;

	private final JdbcClient jdbc;
	private final TransactionTemplate transaction;
	private final ChatProperties properties;
	private final Clock clock;
	private final ChatMode mode;

	public ConversationService(JdbcClient jdbc, PlatformTransactionManager transactionManager,
			ChatProperties properties, Clock clock, ChatModeProperties modeProperties) {
		this.jdbc = jdbc;
		this.transaction = new TransactionTemplate(transactionManager);
		this.properties = properties;
		this.clock = clock;
		this.mode = modeProperties.mode();
	}

	public ConversationView create(UUID accountId) {
		return create(accountId, null);
	}

	public ConversationView create(UUID accountId, ConversationCreateRequest request) {
		return transaction.execute(status -> {
			ChatPurpose purpose = ChatPurpose.parse(request == null ? null : request.purpose());
			UUID knowledgeBaseId = request == null ? null : request.knowledgeBaseId();
			if (purpose == ChatPurpose.CHAT && knowledgeBaseId != null) {
				throw ChatApiException.badRequest("invalid_knowledge_base",
						"CHAT conversations cannot bind a knowledge base.");
			}
			if (purpose == ChatPurpose.RAG) {
				if (knowledgeBaseId == null) {
					throw ChatApiException.badRequest("knowledge_base_required",
							"RAG conversations require a knowledge base.");
				}
				boolean owned = jdbc.sql("""
						select exists (
							select 1 from knowledge_base b
							join account a on a.id = b.account_id
							where b.id = :knowledgeBaseId and b.account_id = :accountId
								and a.enabled
						)
						""")
					.param("knowledgeBaseId", knowledgeBaseId)
					.param("accountId", accountId)
					.query(Boolean.class)
					.single();
				if (!owned) {
					throw ChatApiException.notFound(null);
				}
			}
			ChatDatabase.lockAdmission(jdbc);
			Integer conversations = jdbc.sql(
					"select count(*) from conversation where deleted_at is null")
				.query(Integer.class)
				.single();
			if (conversations >= properties.maxConversations()) {
				throw ChatApiException.capacity("The conversation limit is exhausted.", null);
			}
			UUID id = UUID.randomUUID();
			Instant now = clock.instant();
			jdbc.sql("""
					insert into conversation
						(id, account_id, title, history_code_points, mode, purpose,
							knowledge_base_id, created_at, updated_at)
					values (:id, :accountId, 'New chat', 0, :mode, :purpose,
						:knowledgeBaseId, :now, :now)
					""")
				.param("id", id)
				.param("accountId", accountId)
				.param("mode", mode.name())
				.param("purpose", purpose.name())
				.param("knowledgeBaseId", knowledgeBaseId)
				.param("now", Timestamp.from(now))
				.update();
			return new ConversationView(id, "New chat", mode.name(), purpose.name(),
					knowledgeBaseId, now, now);
		});
	}

	public PageResult<ConversationView> list(UUID accountId, int page, int size) {
		validatePaging(page, size);
		Long total = jdbc.sql("""
				select count(*) from conversation
				where account_id = :accountId and mode = :mode and deleted_at is null
				""")
			.param("accountId", accountId)
			.param("mode", mode.name())
			.query(Long.class)
			.single();
		List<ConversationView> items = jdbc.sql("""
				select id, title, mode, purpose, knowledge_base_id, created_at, updated_at
				from conversation
				where account_id = :accountId and mode = :mode and deleted_at is null
				order by updated_at desc, id
				limit :limit offset :offset
				""")
			.param("accountId", accountId)
			.param("mode", mode.name())
			.param("limit", size)
			.param("offset", (long) page * size)
			.query((rs, row) -> new ConversationView(rs.getObject("id", UUID.class),
					rs.getString("title"), rs.getString("mode"), rs.getString("purpose"),
					rs.getObject("knowledge_base_id", UUID.class),
					rs.getTimestamp("created_at").toInstant(),
					rs.getTimestamp("updated_at").toInstant()))
			.list();
		return new PageResult<>(List.copyOf(items), total, page, size);
	}

	public PageResult<TurnView> turns(UUID accountId, UUID conversationId, int page, int size) {
		validatePaging(page, size);
		requireConversation(accountId, conversationId);
		Long total = jdbc.sql("""
				select count(*) from chat_turn where conversation_id = :conversationId
				""")
			.param("conversationId", conversationId)
			.query(Long.class)
			.single();
		List<TurnRow> rows = jdbc.sql("""
				select id, sequence, user_message, assistant_message, created_at
				from chat_turn
				where conversation_id = :conversationId
				order by sequence asc
				limit :limit offset :offset
				""")
			.param("conversationId", conversationId)
			.param("limit", size)
			.param("offset", (long) page * size)
			.query((rs, row) -> new TurnRow(rs.getLong("id"), rs.getInt("sequence"),
					rs.getString("user_message"), rs.getString("assistant_message"),
					rs.getTimestamp("created_at").toInstant()))
			.list();
		List<TurnView> items = rows.stream()
			.map(row -> new TurnView(row.sequence(), row.userMessage(), row.assistantMessage(),
					row.createdAt(), citations(row.id())))
			.toList();
		return new PageResult<>(List.copyOf(items), total, page, size);
	}

	private List<TurnCitationView> citations(long turnId) {
		return jdbc.sql("""
				select c.citation_index, c.document_id, c.version_id, c.chunk_id, c.filename,
					c.start_offset, c.end_offset,
					not exists (
						select 1 from knowledge_document d where d.id = c.document_id
					) as deleted,
					exists (
						select 1 from knowledge_document d
						where d.id = c.document_id and d.active_version_id <> c.version_id
					) as historical
				from chat_turn_citation c
				where c.turn_id = :turnId
				order by c.citation_index
				""")
			.param("turnId", turnId)
			.query((rs, row) -> new TurnCitationView(rs.getInt("citation_index"),
					rs.getObject("document_id", UUID.class),
					rs.getObject("version_id", UUID.class),
					rs.getObject("chunk_id", UUID.class), rs.getString("filename"),
					rs.getInt("start_offset"), rs.getInt("end_offset"), rs.getBoolean("deleted"),
					rs.getBoolean("historical")))
			.list();
	}

	public void delete(UUID accountId, UUID conversationId) {
		transaction.executeWithoutResult(status -> {
			ChatDatabase.lockAccount(jdbc, accountId);
			Optional<UUID> existing = jdbc.sql("""
					select id from conversation
					where id = :conversationId
						and account_id = :accountId
						and mode = :mode
						and deleted_at is null
					for update
					""")
				.param("conversationId", conversationId)
				.param("accountId", accountId)
				.param("mode", mode.name())
				.query(UUID.class)
				.optional();
			if (existing.isEmpty()) {
				throw ChatApiException.notFound(null);
			}
			Timestamp now = Timestamp.from(clock.instant());
			jdbc.sql("""
					update chat_run
					set status = 'CANCELLED', failure_code = 'conversation_deleted', ended_at = :now
					where conversation_id = :conversationId and status = 'RUNNING'
					""")
				.param("now", now)
				.param("conversationId", conversationId)
				.update();
			jdbc.sql("delete from chat_turn where conversation_id = :conversationId")
				.param("conversationId", conversationId)
				.update();
			jdbc.sql("""
					update conversation
					set title = null, history_code_points = 0, deleted_at = :now, updated_at = :now
					where id = :conversationId
					""")
				.param("now", now)
				.param("conversationId", conversationId)
				.update();
		});
	}

	public ConversationView rename(UUID accountId, UUID conversationId, String rawTitle) {
		String title = rawTitle == null ? "" : rawTitle.strip();
		if (title.isEmpty() || title.codePointCount(0, title.length()) > 200) {
			throw ChatApiException.badRequest("invalid_title",
					"Conversation title must contain 1 to 200 characters.");
		}
		return transaction.execute(status -> {
			ChatDatabase.lockAccount(jdbc, accountId);
			Optional<ConversationRow> existing = jdbc.sql("""
					select id, created_at from conversation
					where id = :conversationId
						and account_id = :accountId
						and mode = :mode
						and deleted_at is null
					for update
					""")
				.param("conversationId", conversationId)
				.param("accountId", accountId)
				.param("mode", mode.name())
				.query((rs, row) -> new ConversationRow(rs.getObject("id", UUID.class),
						rs.getTimestamp("created_at").toInstant()))
				.optional();
			if (existing.isEmpty()) {
				throw ChatApiException.notFound(null);
			}
			Timestamp now = Timestamp.from(clock.instant());
			jdbc.sql("""
					update conversation set title = :title, updated_at = :now
					where id = :conversationId
						and account_id = :accountId
						and mode = :mode
						and deleted_at is null
					""")
				.param("title", title)
				.param("now", now)
				.param("conversationId", conversationId)
				.param("accountId", accountId)
				.param("mode", mode.name())
				.update();
			ConversationPurposeRow purpose = jdbc.sql("""
					select purpose, knowledge_base_id from conversation where id = :id
					""")
				.param("id", conversationId)
				.query((rs, row) -> new ConversationPurposeRow(rs.getString("purpose"),
						rs.getObject("knowledge_base_id", UUID.class)))
				.single();
			return new ConversationView(conversationId, title, mode.name(), purpose.purpose(),
					purpose.knowledgeBaseId(), existing.get().createdAt(), now.toInstant());
		});
	}

	public RunView run(UUID accountId, UUID conversationId, UUID runId) {
		requireConversation(accountId, conversationId);
		Optional<RunRow> run = jdbc.sql("""
				select status, failure_code from chat_run
				where id = :runId
					and conversation_id = :conversationId
					and account_id = :accountId
				""")
			.param("runId", runId)
			.param("conversationId", conversationId)
			.param("accountId", accountId)
			.query((rs, row) -> new RunRow(rs.getString("status"), rs.getString("failure_code")))
			.optional();
		if (run.isEmpty()) {
			throw ChatApiException.runNotFound(runId);
		}
		String userMessage = null;
		String assistantMessage = null;
		if ("SUCCEEDED".equals(run.get().status())) {
			Optional<ChatStore.TurnRecord> turn = jdbc.sql("""
					select user_message, assistant_message from chat_turn
					where run_id = :runId and conversation_id = :conversationId
					""")
				.param("runId", runId)
				.param("conversationId", conversationId)
				.query((rs, row) -> new ChatStore.TurnRecord(rs.getString("user_message"),
						rs.getString("assistant_message")))
				.optional();
			if (turn.isPresent()) {
				userMessage = turn.get().userMessage();
				assistantMessage = turn.get().assistantMessage();
			}
		}
		return new RunView(runId, conversationId, run.get().status(), run.get().failureCode(),
				userMessage, assistantMessage);
	}

	private void requireConversation(UUID accountId, UUID conversationId) {
		boolean exists = jdbc.sql("""
				select exists (
					select 1 from conversation
					where id = :conversationId
						and account_id = :accountId
						and mode = :mode
						and deleted_at is null
				)
				""")
			.param("conversationId", conversationId)
			.param("accountId", accountId)
			.param("mode", mode.name())
			.query(Boolean.class)
			.single();
		if (!exists) {
			throw ChatApiException.notFound(null);
		}
	}

	private void validatePaging(int page, int size) {
		if (page < 0 || page > MAX_PAGE || size < 1 || size > MAX_PAGE_SIZE) {
			throw ChatApiException.badRequest("invalid_pagination",
					"page must be between 0 and " + MAX_PAGE + " and size between 1 and " + MAX_PAGE_SIZE + ".");
		}
	}

	private record RunRow(String status, String failureCode) {
	}

	private record TurnRow(long id, int sequence, String userMessage, String assistantMessage,
			Instant createdAt) {
	}

	private record ConversationRow(UUID id, Instant createdAt) {
	}

	private record ConversationPurposeRow(String purpose, UUID knowledgeBaseId) {
	}

}
