package dev.ragent.next.chat;

import java.util.UUID;

import org.springframework.http.HttpStatus;

public class ChatApiException extends RuntimeException {

	private final HttpStatus status;
	private final String code;
	private final UUID runId;
	private final String runStatus;

	public ChatApiException(HttpStatus status, String code, String detail, UUID runId, String runStatus) {
		super(detail);
		this.status = status;
		this.code = code;
		this.runId = runId;
		this.runStatus = runStatus;
	}

	public static ChatApiException badRequest(String code, String detail) {
		return new ChatApiException(HttpStatus.BAD_REQUEST, code, detail, null, null);
	}

	public static ChatApiException notFound(UUID runId) {
		return new ChatApiException(HttpStatus.NOT_FOUND, "conversation_not_found",
				"The conversation does not exist or has expired.", runId, "NOT_ACCEPTED");
	}

	public static ChatApiException runNotFound(UUID runId) {
		return new ChatApiException(HttpStatus.NOT_FOUND, "run_not_found",
				"The Run does not exist or has expired.", runId, "NOT_ACCEPTED");
	}

	public static ChatApiException accountRevoked(UUID runId) {
		return new ChatApiException(HttpStatus.UNAUTHORIZED, "account_revoked",
				"The account is disabled or its credentials changed.", runId, "NOT_ACCEPTED");
	}

	public static ChatApiException duplicateRun(UUID runId, RunStatus status) {
		return new ChatApiException(HttpStatus.CONFLICT, "duplicate_run",
				"This Run has already been accepted.", runId, status.name());
	}

	public static ChatApiException idempotencyConflict(UUID runId, RunStatus status) {
		return new ChatApiException(HttpStatus.CONFLICT, "idempotency_conflict",
				"This Run ID is already bound to a different request.", runId,
				status == null ? "NOT_ACCEPTED" : status.name());
	}

	public static ChatApiException conflict(String code, String detail, UUID runId, RunStatus status) {
		return new ChatApiException(HttpStatus.CONFLICT, code, detail, runId,
				status == null ? "NOT_ACCEPTED" : status.name());
	}

	public static ChatApiException capacity(String detail, UUID runId) {
		return new ChatApiException(HttpStatus.TOO_MANY_REQUESTS, "capacity_exhausted", detail, runId,
				"NOT_ACCEPTED");
	}

	public static ChatApiException executorUnavailable(UUID runId) {
		return new ChatApiException(HttpStatus.SERVICE_UNAVAILABLE, "executor_unavailable",
				"The chat executor is unavailable.", runId, "NOT_ACCEPTED");
	}

	public static ChatApiException unavailable(String detail) {
		return new ChatApiException(HttpStatus.SERVICE_UNAVAILABLE, "chat_runtime_unavailable",
				detail, null, "NOT_ACCEPTED");
	}

	public static ChatApiException instanceOwnershipLost(UUID runId) {
		return new ChatApiException(HttpStatus.SERVICE_UNAVAILABLE, "instance_ownership_lost",
				"This web instance no longer owns the persistent runtime.", runId, "RUNNING");
	}

	public HttpStatus status() {
		return status;
	}

	public String code() {
		return code;
	}

	public UUID runId() {
		return runId;
	}

	public String runStatus() {
		return runStatus;
	}

}
