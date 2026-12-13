package dev.ragent.next.chat;

import java.nio.charset.StandardCharsets;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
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

import dev.ragent.next.chat.ChatModelClient.ChatModelRequest;
import dev.ragent.next.chat.ChatModelClient.DispatchProfile;
import dev.ragent.next.chat.ChatModelClient.PreparedRequest;
import dev.ragent.next.chat.ChatModelClient.Usage;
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
			boolean startsConversation, String message, InstanceOwnership ownership) {
		return accept(accountId, accountVersion, conversationId, runId, startsConversation, message,
				ownership, ContextPolicy.unbounded());
	}

	@Override
	public AcceptedRun accept(UUID accountId, int accountVersion, UUID conversationId, UUID runId,
			boolean startsConversation, String message, InstanceOwnership ownership,
			ContextPolicy contextPolicy) {
		return Objects.requireNonNull(transaction.execute(status -> acceptInTransaction(accountId,
				accountVersion, conversationId, runId, startsConversation, message, ownership,
				contextPolicy)));
	}

	private AcceptedRun acceptInTransaction(UUID accountId, int accountVersion, UUID conversationId,
			UUID runId, boolean startsConversation, String message, InstanceOwnership ownership,
			ContextPolicy contextPolicy) {
		requireOwnedInstance(runId, ownership);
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
				select id, account_id, history_code_points, mode, purpose, knowledge_base_id,
					deleted_at
				from conversation
				where id = :conversationId
				for update
				""")
			.param("conversationId", conversationId)
			.query((rs, row) -> new ConversationRow(rs.getObject("id", UUID.class),
					rs.getObject("account_id", UUID.class), rs.getInt("history_code_points"),
					ChatMode.valueOf(rs.getString("mode")),
					ChatPurpose.valueOf(rs.getString("purpose")),
					rs.getObject("knowledge_base_id", UUID.class),
					rs.getTimestamp("deleted_at") == null ? null
							: rs.getTimestamp("deleted_at").toInstant()))
			.optional();
		if (conversation.isPresent()
				&& (!accountId.equals(conversation.get().accountId())
						|| conversation.get().deletedAt() != null
						|| conversation.get().mode() != contextPolicy.mode()
						|| conversation.get().purpose() != contextPolicy.purpose()
						|| (contextPolicy.knowledgeBaseId() != null
								&& !java.util.Objects.equals(conversation.get().knowledgeBaseId(),
										contextPolicy.knowledgeBaseId())))) {
			throw ChatApiException.notFound(runId);
		}
		UUID effectiveKnowledgeBaseId = contextPolicy.knowledgeBaseId();
		if (effectiveKnowledgeBaseId == null && conversation.isPresent()) {
			effectiveKnowledgeBaseId = conversation.get().knowledgeBaseId();
		}
		if (contextPolicy.purpose() == ChatPurpose.RAG && effectiveKnowledgeBaseId == null) {
			throw ChatApiException.badRequest("knowledge_base_required",
					"RAG conversations require a knowledge base.");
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
						(id, account_id, title, history_code_points, mode, purpose,
							knowledge_base_id, created_at, updated_at)
					values (:id, :accountId, :title, 0, :mode, :purpose,
						:knowledgeBaseId, :now, :now)
					""")
				.param("id", conversationId)
				.param("accountId", accountId)
				.param("title", NEW_CHAT_TITLE)
				.param("mode", contextPolicy.mode().name())
				.param("purpose", contextPolicy.purpose().name())
				.param("knowledgeBaseId", effectiveKnowledgeBaseId)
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
		int globalRuns = count("""
				select count(*)
				from chat_run r
				join conversation c on c.id = r.conversation_id
				where c.deleted_at is null
				""");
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
						status, started_at, instance_id)
				values (:id, :conversationId, :accountId, :accountVersion, :fingerprint,
					'RUNNING', :now, :instanceId)
				""")
			.param("id", runId)
			.param("conversationId", conversationId)
			.param("accountId", accountId)
			.param("accountVersion", account.sessionVersion())
			.param("fingerprint", fingerprint)
			.param("now", Timestamp.from(now))
			.param("instanceId", ownership.instanceId())
			.update();
		jdbc.sql("update conversation set updated_at = :now where id = :conversationId")
			.param("now", Timestamp.from(now))
			.param("conversationId", conversationId)
			.update();

		List<TurnRecord> storedHistory = jdbc.sql("""
				select user_message, assistant_message
				from chat_turn
				where conversation_id = :conversationId
				order by sequence asc
				""")
			.param("conversationId", conversationId)
			.query((rs, row) -> new TurnRecord(rs.getString("user_message"),
					rs.getString("assistant_message")))
			.list();
		ModelContextSelector.Selection selected = ModelContextSelector.select(
				contextPolicy.systemPrompt(), message, storedHistory, contextPolicy.maxInputTokens());
		return new AcceptedRun(accountId, conversationId, runId, message, selected.history(), now,
				conversationCreated, account.sessionVersion(), ownership.instanceId(),
				ownership.required(), contextPolicy.purpose(), effectiveKnowledgeBaseId);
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
	public DispatchAttempt prepareAttempt(AcceptedRun acceptedRun, ChatModelRequest request,
			DispatchProfile dispatchProfile) {
		long reservedInputTokens = AttemptBudgetEstimator.estimateInputTokens(
				dispatchProfile.systemPrompt(), request);
		return Objects.requireNonNull(transaction.execute(status -> prepareAttemptInTransaction(
				acceptedRun, request, dispatchProfile, reservedInputTokens)));
	}

	@Override
	public DispatchAttempt prepareAttempt(AcceptedRun acceptedRun, PreparedRequest request,
			DispatchProfile dispatchProfile) {
		return Objects.requireNonNull(transaction.execute(status -> prepareAttemptInTransaction(
				acceptedRun, request.request(), dispatchProfile, request.estimatedInputTokens())));
	}

	private DispatchAttempt prepareAttemptInTransaction(AcceptedRun acceptedRun,
			ChatModelRequest request, DispatchProfile dispatchProfile, long reservedInputTokens) {
		Instant now = clock.instant();
		requireOwnedInstance(acceptedRun.runId(), new InstanceOwnership(acceptedRun.instanceId(),
				acceptedRun.ownershipRequired()));
		Optional<AccountRow> account = lockAccount(acceptedRun.accountId());
		if (account.isEmpty() || !account.get().enabled()
				|| account.get().sessionVersion() != acceptedRun.accountVersion()) {
			throw ChatApiException.accountRevoked(acceptedRun.runId());
		}
		RunDispatchRow run = jdbc.sql("""
				select r.status, r.account_version, r.instance_id, c.mode, c.purpose,
					c.knowledge_base_id, c.deleted_at
				from chat_run r
				join conversation c on c.id = r.conversation_id
				where r.id = :runId
					and r.conversation_id = :conversationId
					and r.account_id = :accountId
				for update of r, c
				""")
			.param("runId", acceptedRun.runId())
			.param("conversationId", acceptedRun.conversationId())
			.param("accountId", acceptedRun.accountId())
			.query((rs, row) -> new RunDispatchRow(RunStatus.valueOf(rs.getString("status")),
					rs.getInt("account_version"), rs.getObject("instance_id", UUID.class),
					ChatMode.valueOf(rs.getString("mode")),
					ChatPurpose.valueOf(rs.getString("purpose")),
					rs.getObject("knowledge_base_id", UUID.class),
					rs.getTimestamp("deleted_at") == null ? null
							: rs.getTimestamp("deleted_at").toInstant()))
			.optional()
			.orElseThrow(() -> ChatApiException.runNotFound(acceptedRun.runId()));
		if (run.status() != RunStatus.RUNNING || run.deletedAt() != null) {
			throw ChatApiException.conflict("dispatch_not_allowed",
					"The Run is no longer dispatchable.", acceptedRun.runId(), run.status());
		}
		if (run.mode() != dispatchProfile.mode()) {
			throw ChatApiException.conflict("conversation_mode_mismatch",
					"The conversation is isolated to a different Chat mode.", acceptedRun.runId(),
					run.status());
		}
		if (run.purpose() != acceptedRun.purpose()) {
			throw ChatApiException.conflict("dispatch_not_allowed",
					"The Run purpose no longer matches its conversation.", acceptedRun.runId(),
					run.status());
		}
		if (acceptedRun.purpose() == ChatPurpose.RAG) {
			requireDispatchableEvidence(acceptedRun, run.knowledgeBaseId(), request.evidence());
		}
		if (run.accountVersion() != acceptedRun.accountVersion()) {
			throw ChatApiException.accountRevoked(acceptedRun.runId());
		}
		if (!run.instanceId().equals(acceptedRun.instanceId())) {
			throw ChatApiException.instanceOwnershipLost(acceptedRun.runId());
		}
		boolean attemptExists = jdbc.sql("select exists (select 1 from model_attempt where run_id = :runId)")
			.param("runId", acceptedRun.runId())
			.query(Boolean.class)
			.single();
		if (attemptExists) {
			throw ChatApiException.conflict("attempt_already_recorded",
					"This Run already has a durable Attempt.", acceptedRun.runId(), RunStatus.RUNNING);
		}

		UUID attemptId = UUID.randomUUID();
		if (!dispatchProfile.budgeted()) {
			insertAttempt(attemptId, acceptedRun.runId(), null, dispatchProfile, now,
					0, 0, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
					BigDecimal.ZERO, BigDecimal.ZERO,
					AttemptUsageState.NOT_APPLICABLE, AttemptCostState.NOT_APPLICABLE);
			return new DispatchAttempt(attemptId, acceptedRun.runId(), null, dispatchProfile.mode(),
					0, 0, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
					AttemptUsageState.NOT_APPLICABLE, AttemptCostState.NOT_APPLICABLE, null);
		}

		GrantRow grant = jdbc.sql("""
				select id, environment, data_policy, rag_allowed, provider, model, state,
					valid_from, expires_at,
					deadline_ms, budget_scope,
					max_calls, max_input_tokens_per_call, max_output_tokens_per_call,
					max_cost_usd, input_usd_per_token, output_usd_per_token,
					cache_hit_input_usd_per_token, cache_miss_input_usd_per_token
				from live_grant
				where grant_key = :grantKey
				""")
			.param("grantKey", dispatchProfile.grantKey())
			.query((rs, row) -> new GrantRow(rs.getObject("id", UUID.class),
					rs.getString("environment"), rs.getString("data_policy"),
					rs.getBoolean("rag_allowed"),
					rs.getString("provider"), rs.getString("model"),
					rs.getString("state"), rs.getTimestamp("valid_from").toInstant(),
					rs.getTimestamp("expires_at").toInstant(), rs.getLong("deadline_ms"),
					rs.getString("budget_scope"), rs.getInt("max_calls"),
					rs.getInt("max_input_tokens_per_call"),
					rs.getInt("max_output_tokens_per_call"), rs.getBigDecimal("max_cost_usd"),
					rs.getBigDecimal("input_usd_per_token"),
					rs.getBigDecimal("output_usd_per_token"),
					rs.getBigDecimal("cache_hit_input_usd_per_token"),
					rs.getBigDecimal("cache_miss_input_usd_per_token")))
			.optional()
			.orElseThrow(() -> ChatApiException.conflict("grant_not_found",
					"The persistent model grant does not exist.", acceptedRun.runId(), RunStatus.RUNNING));
		boolean product = ProductLiveContract.ENVIRONMENT.equals(grant.environment());
		if (product) {
			ProductBudgetGuard guard = lockProductBudgetGuard();
			if (!"NORMAL".equals(guard.state())) {
				throw ChatApiException.conflict("product_budget_frozen",
						"Product Live is frozen pending explicit budget anomaly review.",
						acceptedRun.runId(), RunStatus.RUNNING);
			}
		}
		grant = lockGrantById(grant.id());
		requireDispatchableGrant(grant, dispatchProfile, acceptedRun.runId(),
				acceptedRun.purpose(), now);

		if (reservedInputTokens > grant.maxInputTokensPerCall()) {
			throw ChatApiException.conflict("budget_exhausted",
					"The request exceeds the grant's input-token allowance.", acceptedRun.runId(),
					RunStatus.RUNNING);
		}
		int reservedOutputTokens = grant.maxOutputTokensPerCall();
		BigDecimal reservedCost = cost(grant.cacheMissInputUsdPerToken(), reservedInputTokens,
				grant.outputUsdPerToken(), reservedOutputTokens);
		GrantUsage usage = product
				? jdbc.sql("""
						select count(*) as used_calls,
							coalesce(sum(case when a.cost_state = 'KNOWN' then a.actual_cost_usd
								else a.reserved_cost_usd end), 0) as committed_cost
						from model_attempt a
						join live_grant g on g.id = a.grant_id
						where g.environment = 'PRODUCT'
						""")
					.query((rs, row) -> new GrantUsage(rs.getLong("used_calls"),
							rs.getBigDecimal("committed_cost")))
					.single()
				: jdbc.sql("""
						select count(*) as used_calls,
							coalesce(sum(case when a.cost_state = 'KNOWN' then a.actual_cost_usd
								else a.reserved_cost_usd end), 0) as committed_cost
						from model_attempt a
						where a.grant_id = :grantId
						""")
					.param("grantId", grant.id())
					.query((rs, row) -> new GrantUsage(rs.getLong("used_calls"),
							rs.getBigDecimal("committed_cost")))
					.single();
		if (usage.usedCalls() >= grant.maxCalls()
				|| usage.committedCost().add(reservedCost).compareTo(grant.maxCostUsd()) > 0) {
			throw ChatApiException.conflict("budget_exhausted",
					"The persistent model budget is exhausted.", acceptedRun.runId(), RunStatus.RUNNING);
		}

		insertAttempt(attemptId, acceptedRun.runId(), grant.id(), dispatchProfile, now,
				reservedInputTokens, reservedOutputTokens, reservedCost,
				grant.inputUsdPerToken(), grant.outputUsdPerToken(),
				grant.cacheHitInputUsdPerToken(), grant.cacheMissInputUsdPerToken(),
				AttemptUsageState.UNKNOWN, AttemptCostState.UNKNOWN);
		return new DispatchAttempt(attemptId, acceptedRun.runId(), grant.id(), dispatchProfile.mode(),
				reservedInputTokens, reservedOutputTokens, reservedCost,
				grant.inputUsdPerToken(), grant.outputUsdPerToken(),
				AttemptUsageState.UNKNOWN, AttemptCostState.UNKNOWN, null);
	}

	private void requireDispatchableEvidence(ChatStore.AcceptedRun run, UUID knowledgeBaseId,
			List<RagEvidence> evidence) {
		if (knowledgeBaseId == null || !knowledgeBaseId.equals(run.knowledgeBaseId())
				|| evidence.isEmpty()) {
			throw ChatApiException.conflict("evidence_stale",
					"The RAG knowledge base or retrieved evidence is no longer dispatchable.",
					run.runId(), RunStatus.RUNNING);
		}
		for (RagEvidence item : evidence) {
			boolean active = jdbc.sql("""
					select exists (
						select 1
						from knowledge_base b
						join knowledge_document d
							on d.knowledge_base_id = b.id and d.account_id = b.account_id
						join knowledge_document_version v
							on v.id = d.active_version_id and v.document_id = d.id
						join knowledge_chunk c on c.version_id = v.id
						where b.id = :knowledgeBaseId
							and b.account_id = :accountId
							and d.id = :documentId
							and d.filename = :filename
							and d.status = 'READY'
							and v.id = :versionId
							and v.status = 'READY'
							and c.id = :chunkId
							and c.content_text = :text
							and c.start_offset = :startOffset
							and c.end_offset = :endOffset
					)
					""")
				.param("knowledgeBaseId", knowledgeBaseId)
				.param("accountId", run.accountId())
				.param("documentId", item.documentId())
				.param("filename", item.filename())
				.param("versionId", item.versionId())
				.param("chunkId", item.chunkId())
				.param("text", item.text())
				.param("startOffset", item.startOffset())
				.param("endOffset", item.endOffset())
				.query(Boolean.class)
				.single();
			if (!active) {
				throw ChatApiException.conflict("evidence_stale",
						"The RAG knowledge base or retrieved evidence is no longer dispatchable.",
						run.runId(), RunStatus.RUNNING);
			}
		}
	}

	private void requireDispatchableGrant(GrantRow grant, DispatchProfile profile, UUID runId,
			ChatPurpose purpose, Instant now) {
		if (!"ACTIVE".equals(grant.state())) {
			throw ChatApiException.conflict("grant_revoked",
					"The persistent model grant is not active.", runId, RunStatus.RUNNING);
		}
		if (now.isBefore(grant.validFrom())) {
			throw ChatApiException.conflict("grant_not_active",
					"The persistent model grant is not active yet.", runId, RunStatus.RUNNING);
		}
		if (!now.isBefore(grant.expiresAt())) {
			throw ChatApiException.conflict("grant_expired",
					"The persistent model grant has expired.", runId, RunStatus.RUNNING);
		}
		if (!grant.provider().equals(profile.provider()) || !grant.model().equals(profile.model())) {
			throw ChatApiException.conflict("grant_mismatch",
					"The persistent model grant does not match the configured provider and model.",
					runId, RunStatus.RUNNING);
		}
		if (profile.mode() == ChatMode.STUB) {
			if (!"STUB_SYNTHETIC".equals(grant.environment())
					|| !"SYNTHETIC_ONLY".equals(grant.dataPolicy())) {
				throw ChatApiException.conflict("grant_mismatch",
						"Stub execution requires an isolated synthetic grant.", runId, RunStatus.RUNNING);
			}
		}
		else if (profile.mode() == ChatMode.LIVE) {
			if (!ProductLiveContract.ENVIRONMENT.equals(grant.environment())
					|| !ProductLiveContract.DATA_POLICY.equals(grant.dataPolicy())) {
				throw ChatApiException.conflict("grant_mismatch",
						"Live execution requires a product non-sensitive-data grant.", runId,
						RunStatus.RUNNING);
			}
		}
		else {
			throw ChatApiException.conflict("grant_mismatch",
					"Fake execution does not accept a persistent model grant.", runId, RunStatus.RUNNING);
		}
		if (purpose == ChatPurpose.RAG && !grant.ragAllowed()) {
			throw ChatApiException.conflict("grant_mismatch",
					"The persistent model grant does not explicitly allow RAG.", runId,
					RunStatus.RUNNING);
		}
		if (!profile.dataPolicy().equals(grant.dataPolicy())
				|| profile.deadline().toMillis() != grant.deadlineMs()
				|| grant.maxInputTokensPerCall() != properties.maxInputTokens()
				|| grant.maxOutputTokensPerCall() != properties.maxOutputTokens()) {
			throw ChatApiException.conflict("grant_mismatch",
					"The persistent grant data policy, deadline or token limits do not match the runtime.",
					runId, RunStatus.RUNNING);
		}
	}

	private GrantRow lockGrantById(UUID grantId) {
		return jdbc.sql("""
				select id, environment, data_policy, rag_allowed, provider, model, state,
					valid_from, expires_at,
					deadline_ms, budget_scope,
					max_calls, max_input_tokens_per_call, max_output_tokens_per_call,
					max_cost_usd, input_usd_per_token, output_usd_per_token,
					cache_hit_input_usd_per_token, cache_miss_input_usd_per_token
				from live_grant
				where id = :grantId
				for update
				""")
			.param("grantId", grantId)
			.query((rs, row) -> new GrantRow(rs.getObject("id", UUID.class),
					rs.getString("environment"), rs.getString("data_policy"),
					rs.getBoolean("rag_allowed"),
					rs.getString("provider"), rs.getString("model"),
					rs.getString("state"), rs.getTimestamp("valid_from").toInstant(),
					rs.getTimestamp("expires_at").toInstant(), rs.getLong("deadline_ms"),
					rs.getString("budget_scope"), rs.getInt("max_calls"),
					rs.getInt("max_input_tokens_per_call"),
					rs.getInt("max_output_tokens_per_call"), rs.getBigDecimal("max_cost_usd"),
					rs.getBigDecimal("input_usd_per_token"),
					rs.getBigDecimal("output_usd_per_token"),
					rs.getBigDecimal("cache_hit_input_usd_per_token"),
					rs.getBigDecimal("cache_miss_input_usd_per_token")))
			.single();
	}

	private void insertAttempt(UUID attemptId, UUID runId, UUID grantId, DispatchProfile profile,
			Instant now, long reservedInputTokens, int reservedOutputTokens, BigDecimal reservedCost,
			BigDecimal inputRate, BigDecimal outputRate, BigDecimal cacheHitRate,
			BigDecimal cacheMissRate, AttemptUsageState usageState, AttemptCostState costState) {
		jdbc.sql("""
				insert into model_attempt
					(id, run_id, grant_id, mode, provider, model, dispatch_state,
						possible_dispatch_at, usage_state, cost_state, reserved_input_tokens,
						reserved_output_tokens, reserved_cost_usd, input_usd_per_token,
						output_usd_per_token, cache_hit_input_usd_per_token,
						cache_miss_input_usd_per_token, created_at, updated_at)
				values (:id, :runId, :grantId, :mode, :provider, :model, 'POSSIBLY_DISPATCHED',
					:now, :usageState, :costState, :reservedInputTokens, :reservedOutputTokens,
					:reservedCost, :inputRate, :outputRate, :cacheHitRate, :cacheMissRate,
					:now, :now)
				""")
			.param("id", attemptId)
			.param("runId", runId)
			.param("grantId", grantId)
			.param("mode", profile.mode().name())
			.param("provider", profile.provider())
			.param("model", profile.model())
			.param("now", Timestamp.from(now))
			.param("usageState", usageState.name())
			.param("costState", costState.name())
			.param("reservedInputTokens", reservedInputTokens)
			.param("reservedOutputTokens", reservedOutputTokens)
			.param("reservedCost", reservedCost)
			.param("inputRate", inputRate)
			.param("outputRate", outputRate)
			.param("cacheHitRate", cacheHitRate)
			.param("cacheMissRate", cacheMissRate)
			.update();
	}

	@Override
	public void dispatchStarted(DispatchAttempt attempt) {
		int updated = jdbc.sql("""
				update model_attempt
				set dispatch_state = case when dispatch_state = 'FINISHED'
						then dispatch_state else 'STARTED' end,
					dispatch_started_at = coalesce(dispatch_started_at, :now),
					updated_at = :now
				where id = :attemptId and run_id = :runId
				""")
			.param("now", Timestamp.from(clock.instant()))
			.param("attemptId", attempt.id())
			.param("runId", attempt.runId())
			.update();
		if (updated != 1) {
			throw new IllegalStateException("The durable model Attempt no longer exists");
		}
	}

	@Override
	public AttemptSettlement settleCompleted(DispatchAttempt attempt, Usage usage) {
		return Objects.requireNonNull(transaction.execute(status -> {
			Instant now = clock.instant();
			GrantRow grant = lockAttemptGrant(attempt);
			boolean product = grant != null
					&& ProductLiveContract.ENVIRONMENT.equals(grant.environment());
			AttemptRow current = lockAttempt(attempt);
			if (current.settledAt() != null) {
				return AttemptSettlement.ALREADY_SETTLED;
			}
			if (current.grantId() == null) {
				settleUnbudgetedAttempt(current, ProviderResult.SUCCEEDED, now);
				return AttemptSettlement.NOT_APPLICABLE;
			}
			if (!usage.known()) {
				settleUnknownAttempt(current, ProviderResult.SUCCEEDED, null, now);
				return AttemptSettlement.UNKNOWN_RETAINED;
			}
			AttemptUsagePolicy.AppliedUsage applied;
			try {
				applied = AttemptUsagePolicy.apply(usage.inputTokens(), usage.outputTokens(),
						usage.cachedInputTokens(), current.reservedInputTokens(),
						current.reservedOutputTokens(), current.reservedCostUsd(),
						current.cacheHitInputUsdPerToken(),
						current.cacheMissInputUsdPerToken(), current.outputUsdPerToken());
			}
			catch (IllegalArgumentException exception) {
				settleUsageAnomalyAttempt(current, ProviderResult.SUCCEEDED,
						"invalid_provider_usage", now);
				if (product) {
					freezeProductBudget(grant.id(), now);
				}
				return AttemptSettlement.OUTSIDE_RESERVATION;
			}
			jdbc.sql("""
					update model_attempt
					set dispatch_state = 'FINISHED',
						provider_result = 'SUCCEEDED',
						provider_failure_code = :failureCode,
						usage_state = 'KNOWN',
						cost_state = 'KNOWN',
						input_tokens = :inputTokens,
						output_tokens = :outputTokens,
						cached_input_tokens = :cachedInputTokens,
						actual_cost_usd = :actualCost,
						resolution_state = 'KNOWN_USAGE',
						resolution_note = :resolutionNote,
						anomaly_state = :anomalyState,
						resolved_at = :now,
						settled_at = :now,
						updated_at = :now
					where id = :attemptId
					""")
				.param("failureCode", applied.withinReservation() ? null : "usage_over_reservation")
				.param("inputTokens", applied.inputTokens())
				.param("outputTokens", applied.outputTokens())
				.param("cachedInputTokens", applied.cachedInputTokens())
				.param("actualCost", applied.actualCost())
				.param("resolutionNote", applied.withinReservation()
						? "Provider usage settled under the reserved worst case."
						: "Provider usage exceeded its reservation and requires review.")
				.param("anomalyState", applied.withinReservation() ? "NONE" : "UNRESOLVED")
				.param("now", Timestamp.from(now))
				.param("attemptId", current.id())
				.update();
			if (!applied.withinReservation()) {
				if (product) {
					freezeProductBudget(grant.id(), now);
				}
				else {
					freezeGrant(grant.id(), now);
				}
			}
			return applied.withinReservation() ? AttemptSettlement.KNOWN
					: AttemptSettlement.OUTSIDE_RESERVATION;
		}));
	}

	@Override
	public AttemptSettlement settleProviderResult(DispatchAttempt attempt, ProviderResult result,
			String failureCode) {
		return Objects.requireNonNull(transaction.execute(status -> {
			Instant now = clock.instant();
			GrantRow grant = lockAttemptGrant(attempt);
			boolean product = grant != null
					&& ProductLiveContract.ENVIRONMENT.equals(grant.environment());
			AttemptRow current = lockAttempt(attempt);
			if (current.settledAt() != null) {
				return AttemptSettlement.ALREADY_SETTLED;
			}
			if (current.grantId() == null) {
				settleUnbudgetedAttempt(current, result, now);
				return AttemptSettlement.NOT_APPLICABLE;
			}
			if (result == ProviderResult.USAGE_ANOMALY) {
				settleUsageAnomalyAttempt(current, result, failureCode, now);
				if (product) {
					freezeProductBudget(grant.id(), now);
				}
				return AttemptSettlement.OUTSIDE_RESERVATION;
			}
			settleUnknownAttempt(current, result, failureCode, now);
			return AttemptSettlement.UNKNOWN_RETAINED;
		}));
	}

	private GrantRow lockAttemptGrant(DispatchAttempt attempt) {
		AttemptGrantRow attemptGrant = jdbc.sql("""
				select id, grant_id
				from model_attempt
				where id = :attemptId and run_id = :runId
				""")
			.param("attemptId", attempt.id())
			.param("runId", attempt.runId())
			.query((rs, row) -> new AttemptGrantRow(rs.getObject("id", UUID.class),
					rs.getObject("grant_id", UUID.class)))
			.optional()
			.orElseThrow(() -> new IllegalStateException("The durable model Attempt no longer exists"));
		if (attemptGrant.grantId() == null) {
			return null;
		}
		String environment = jdbc.sql("select environment from live_grant where id = :grantId")
			.param("grantId", attemptGrant.grantId())
			.query(String.class)
			.single();
		if (ProductLiveContract.ENVIRONMENT.equals(environment)) {
			lockProductBudgetGuard();
		}
		return jdbc.sql("""
				select id, environment, data_policy, rag_allowed, provider, model, state,
					valid_from, expires_at,
					deadline_ms, budget_scope,
					max_calls, max_input_tokens_per_call, max_output_tokens_per_call,
					max_cost_usd, input_usd_per_token, output_usd_per_token,
					cache_hit_input_usd_per_token, cache_miss_input_usd_per_token
				from live_grant
				where id = :grantId
				for update
				""")
			.param("grantId", attemptGrant.grantId())
			.query((rs, row) -> new GrantRow(rs.getObject("id", UUID.class),
					rs.getString("environment"), rs.getString("data_policy"),
					rs.getBoolean("rag_allowed"),
					rs.getString("provider"), rs.getString("model"),
					rs.getString("state"), rs.getTimestamp("valid_from").toInstant(),
					rs.getTimestamp("expires_at").toInstant(), rs.getLong("deadline_ms"),
					rs.getString("budget_scope"), rs.getInt("max_calls"),
					rs.getInt("max_input_tokens_per_call"),
					rs.getInt("max_output_tokens_per_call"), rs.getBigDecimal("max_cost_usd"),
					rs.getBigDecimal("input_usd_per_token"),
					rs.getBigDecimal("output_usd_per_token"),
					rs.getBigDecimal("cache_hit_input_usd_per_token"),
					rs.getBigDecimal("cache_miss_input_usd_per_token")))
			.single();
	}

	private AttemptRow lockAttempt(DispatchAttempt attempt) {
		return jdbc.sql("""
				select id, grant_id, reserved_input_tokens, reserved_output_tokens,
					reserved_cost_usd, input_usd_per_token, output_usd_per_token,
					cache_hit_input_usd_per_token, cache_miss_input_usd_per_token, settled_at
				from model_attempt
				where id = :attemptId and run_id = :runId
				for update
				""")
			.param("attemptId", attempt.id())
			.param("runId", attempt.runId())
			.query((rs, row) -> new AttemptRow(rs.getObject("id", UUID.class),
					rs.getObject("grant_id", UUID.class), rs.getLong("reserved_input_tokens"),
					rs.getInt("reserved_output_tokens"), rs.getBigDecimal("reserved_cost_usd"),
					rs.getBigDecimal("input_usd_per_token"),
					rs.getBigDecimal("output_usd_per_token"),
					rs.getBigDecimal("cache_hit_input_usd_per_token"),
					rs.getBigDecimal("cache_miss_input_usd_per_token"),
					rs.getTimestamp("settled_at") == null ? null
							: rs.getTimestamp("settled_at").toInstant()))
			.single();
	}

	private void settleUnbudgetedAttempt(AttemptRow attempt, ProviderResult result, Instant now) {
		jdbc.sql("""
				update model_attempt
				set dispatch_state = 'FINISHED',
					provider_result = :result,
					usage_state = 'NOT_APPLICABLE',
					cost_state = 'NOT_APPLICABLE',
					settled_at = :now,
					updated_at = :now
				where id = :attemptId
				""")
			.param("result", result.name())
			.param("now", Timestamp.from(now))
			.param("attemptId", attempt.id())
			.update();
	}

	private void settleUnknownAttempt(AttemptRow attempt, ProviderResult result, String failureCode,
			Instant now) {
		jdbc.sql("""
				update model_attempt
				set dispatch_state = 'FINISHED',
					provider_result = :result,
					provider_failure_code = :failureCode,
					usage_state = 'UNKNOWN',
					cost_state = 'UNKNOWN',
					settled_at = :now,
					updated_at = :now
				where id = :attemptId
				""")
			.param("result", result.name())
			.param("failureCode", failureCode)
			.param("now", Timestamp.from(now))
			.param("attemptId", attempt.id())
			.update();
	}

	private void settleUsageAnomalyAttempt(AttemptRow attempt, ProviderResult result,
			String failureCode, Instant now) {
		jdbc.sql("""
				update model_attempt
				set dispatch_state = 'FINISHED',
					provider_result = :result,
					provider_failure_code = :failureCode,
					usage_state = 'UNKNOWN',
					cost_state = 'UNKNOWN',
					anomaly_state = 'UNRESOLVED',
					settled_at = :now,
					updated_at = :now
				where id = :attemptId
				""")
			.param("result", result.name())
			.param("failureCode", failureCode)
			.param("now", Timestamp.from(now))
			.param("attemptId", attempt.id())
			.update();
	}

	private ProductBudgetGuard lockProductBudgetGuard() {
		return jdbc.sql("""
				select state, state_reason
				from product_budget_guard
				where id = 1
				for update
				""")
			.query((rs, row) -> new ProductBudgetGuard(rs.getString("state"),
					rs.getString("state_reason")))
			.single();
	}

	private void freezeProductBudget(UUID activeGrantId, Instant now) {
		jdbc.sql("""
				update product_budget_guard
				set state = 'FROZEN',
					state_reason = 'Automatic global PRODUCT freeze after a usage or budget anomaly.',
					updated_at = :now
				where id = 1
				""")
			.param("now", Timestamp.from(now))
			.update();
		jdbc.sql("""
				update live_grant
				set state = 'FROZEN',
					state_reason = 'Automatic global PRODUCT freeze after a usage or budget anomaly.',
					updated_at = :now
				where id = :grantId and state = 'ACTIVE'
				""")
			.param("now", Timestamp.from(now))
			.param("grantId", activeGrantId)
			.update();
	}

	private void freezeGrant(UUID grantId, Instant now) {
		jdbc.sql("""
				update live_grant
				set state = 'FROZEN',
					state_reason = 'Automatic freeze after a budget or usage anomaly.',
					updated_at = :now
				where id = :grantId and state = 'ACTIVE'
				""")
			.param("now", Timestamp.from(now))
			.param("grantId", grantId)
			.update();
	}

	private BigDecimal cost(BigDecimal inputRate, long inputTokens, BigDecimal outputRate,
			long outputTokens) {
		return inputRate.multiply(BigDecimal.valueOf(inputTokens), MathContext.DECIMAL128)
			.add(outputRate.multiply(BigDecimal.valueOf(outputTokens), MathContext.DECIMAL128),
					MathContext.DECIMAL128)
			.setScale(12, RoundingMode.CEILING);
	}

	private BigDecimal cachedCost(BigDecimal cacheHitRate, BigDecimal cacheMissRate,
			long inputTokens, int cachedInputTokens, BigDecimal outputRate, long outputTokens) {
		BigDecimal cached = cacheHitRate.multiply(BigDecimal.valueOf(cachedInputTokens),
				MathContext.DECIMAL128);
		BigDecimal uncached = cacheMissRate.multiply(
				BigDecimal.valueOf(inputTokens - cachedInputTokens), MathContext.DECIMAL128);
		BigDecimal output = outputRate.multiply(BigDecimal.valueOf(outputTokens),
				MathContext.DECIMAL128);
		return cached.add(uncached, MathContext.DECIMAL128)
			.add(output, MathContext.DECIMAL128)
			.setScale(12, RoundingMode.CEILING);
	}

	@Override
	public boolean succeed(AcceptedRun acceptedRun, String assistantMessage,
			List<RagCitation> citations, List<RagEvidence> evidence) {
		return Boolean.TRUE.equals(transaction.execute(status -> {
			Instant now = clock.instant();
			Optional<AccountRow> account = lockAccount(acceptedRun.accountId());
			if (account.isEmpty() || !account.get().enabled()
					|| account.get().sessionVersion() != acceptedRun.accountVersion()) {
				cancelRunningInTransaction(acceptedRun, "account_revoked", now);
				return false;
			}
			Optional<ConversationRow> conversation = jdbc.sql("""
					select id, account_id, history_code_points, mode, purpose,
						knowledge_base_id, deleted_at
					from conversation
					where id = :conversationId
						and account_id = :accountId
					for update
					""")
				.param("conversationId", acceptedRun.conversationId())
				.param("accountId", acceptedRun.accountId())
				.query((rs, row) -> new ConversationRow(rs.getObject("id", UUID.class),
						rs.getObject("account_id", UUID.class), rs.getInt("history_code_points"),
						ChatMode.valueOf(rs.getString("mode")),
						ChatPurpose.valueOf(rs.getString("purpose")),
						rs.getObject("knowledge_base_id", UUID.class),
						rs.getTimestamp("deleted_at") == null ? null
								: rs.getTimestamp("deleted_at").toInstant()))
				.optional();
			if (conversation.isEmpty() || conversation.get().deletedAt() != null) {
				cancelRunningInTransaction(acceptedRun, "conversation_deleted", now);
				return false;
			}
			if (acceptedRun.purpose() == ChatPurpose.RAG && !ragSourcesPresent(acceptedRun,
					conversation.get().knowledgeBaseId(), evidence)) {
				cancelRunningInTransaction(acceptedRun, "knowledge_deleted", now);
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
			if (!citations.isEmpty()) {
				long turnId = jdbc.sql("select id from chat_turn where run_id = :runId")
					.param("runId", acceptedRun.runId())
					.query(Long.class)
					.single();
				for (RagCitation persisted : citations) {
					RagEvidence citation = persisted.evidence();
					jdbc.sql("""
							insert into chat_turn_citation
								(turn_id, citation_index, document_id, version_id, chunk_id,
									filename, start_offset, end_offset)
							values (:turnId, :index, :documentId, :versionId, :chunkId,
								:filename, :startOffset, :endOffset)
							""")
						.param("turnId", turnId)
						.param("index", persisted.index())
						.param("documentId", citation.documentId())
						.param("versionId", citation.versionId())
						.param("chunkId", citation.chunkId())
						.param("filename", citation.filename())
						.param("startOffset", citation.startOffset())
						.param("endOffset", citation.endOffset())
						.update();
				}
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

	private boolean ragSourcesPresent(AcceptedRun run, UUID knowledgeBaseId,
			List<RagEvidence> evidence) {
		if (knowledgeBaseId == null || !knowledgeBaseId.equals(run.knowledgeBaseId())) {
			return false;
		}
		boolean basePresent = jdbc.sql("""
				select exists (
					select 1 from knowledge_base
					where id = :knowledgeBaseId and account_id = :accountId
				)
				""")
			.param("knowledgeBaseId", knowledgeBaseId)
			.param("accountId", run.accountId())
			.query(Boolean.class)
			.single();
		if (!basePresent) {
			return false;
		}
		for (RagEvidence item : evidence) {
			boolean present = jdbc.sql("""
					select exists (
						select 1
						from knowledge_base b
						join knowledge_document d
							on d.knowledge_base_id = b.id and d.account_id = b.account_id
						join knowledge_document_version v
							on v.id = d.active_version_id and v.document_id = d.id
						join knowledge_chunk c on c.version_id = v.id
						where b.id = :knowledgeBaseId
							and b.account_id = :accountId
							and d.id = :documentId
							and d.filename = :filename
							and d.status = 'READY'
							and v.id = :versionId
							and v.status = 'READY'
							and c.id = :chunkId
							and c.content_text = :text
							and c.start_offset = :startOffset
							and c.end_offset = :endOffset
					)
					""")
				.param("knowledgeBaseId", knowledgeBaseId)
				.param("accountId", run.accountId())
				.param("documentId", item.documentId())
				.param("filename", item.filename())
				.param("versionId", item.versionId())
				.param("chunkId", item.chunkId())
				.param("text", item.text())
				.param("startOffset", item.startOffset())
				.param("endOffset", item.endOffset())
				.query(Boolean.class)
				.single();
			if (!present) {
				return false;
			}
		}
		return true;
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

	@Override
	public boolean cancelForRuntimeShutdown(AcceptedRun acceptedRun) {
		return cancelInternal(acceptedRun.accountId(), acceptedRun.conversationId(), acceptedRun.runId(),
				"runtime_shutdown").filter(status -> status == RunStatus.CANCELLED).isPresent();
	}

	private Optional<RunStatus> cancelInternal(UUID accountId, UUID conversationId, UUID runId,
			String failureCode) {
		return transaction.execute(status -> {
			ChatDatabase.lockAccount(jdbc, accountId);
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

	@Override
	public boolean hasUnfinishedRuns(UUID instanceId) {
		return jdbc.sql("""
				select exists (
					select 1 from chat_run
					where instance_id = :instanceId
						and worker_exited_at is null
						and recovered_at is null
				)
				""")
			.param("instanceId", instanceId)
			.query(Boolean.class)
			.single();
	}

	private int count(String sql, Object... arguments) {
		var spec = jdbc.sql(sql);
		for (int index = 0; index < arguments.length; index += 2) {
			spec = spec.param((String) arguments[index], arguments[index + 1]);
		}
		return spec.query(Integer.class).single();
	}

	private void requireOwnedInstance(UUID runId, InstanceOwnership ownership) {
		if (!ownership.required()) {
			return;
		}
		UUID owner = jdbc.sql("""
				select instance_id
				from ragent_runtime.instance_occupancy
				where id = 1
				for share
				""")
			.query(UUID.class)
			.optional()
			.orElseThrow(() -> ChatApiException.instanceOwnershipLost(runId));
		if (!owner.equals(ownership.instanceId())) {
			throw ChatApiException.instanceOwnershipLost(runId);
		}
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

	private record ConversationRow(UUID id, UUID accountId, int historyCodePoints, ChatMode mode,
			ChatPurpose purpose, UUID knowledgeBaseId, Instant deletedAt) {
	}

	private record AccountRow(boolean enabled, int sessionVersion) {
	}

	private record RunDispatchRow(RunStatus status, int accountVersion, UUID instanceId,
			ChatMode mode, ChatPurpose purpose, UUID knowledgeBaseId, Instant deletedAt) {
	}

	private record GrantRow(UUID id, String environment, String dataPolicy, boolean ragAllowed,
			String provider, String model, String state, Instant validFrom, Instant expiresAt,
			long deadlineMs, String budgetScope, int maxCalls,
			int maxInputTokensPerCall, int maxOutputTokensPerCall, BigDecimal maxCostUsd,
			BigDecimal inputUsdPerToken, BigDecimal outputUsdPerToken,
			BigDecimal cacheHitInputUsdPerToken, BigDecimal cacheMissInputUsdPerToken) {
	}

	private record GrantUsage(long usedCalls, BigDecimal committedCost) {
	}

	private record AttemptRow(UUID id, UUID grantId, long reservedInputTokens,
			int reservedOutputTokens, BigDecimal reservedCostUsd, BigDecimal inputUsdPerToken,
			BigDecimal outputUsdPerToken, BigDecimal cacheHitInputUsdPerToken,
			BigDecimal cacheMissInputUsdPerToken, Instant settledAt) {
	}

	private record ProductBudgetGuard(String state, String stateReason) {
	}

	private record AttemptGrantRow(UUID id, UUID grantId) {
	}

}
