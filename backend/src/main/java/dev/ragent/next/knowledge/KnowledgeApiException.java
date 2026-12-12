package dev.ragent.next.knowledge;

import org.springframework.http.HttpStatus;

public class KnowledgeApiException extends RuntimeException {

	private final HttpStatus status;
	private final String code;

	public KnowledgeApiException(HttpStatus status, String code, String detail) {
		super(detail);
		this.status = status;
		this.code = code;
	}

	public static KnowledgeApiException badRequest(String code, String detail) {
		return new KnowledgeApiException(HttpStatus.BAD_REQUEST, code, detail);
	}

	public static KnowledgeApiException notFound() {
		return new KnowledgeApiException(HttpStatus.NOT_FOUND, "knowledge_not_found",
				"The knowledge resource does not exist.");
	}

	public static KnowledgeApiException accountInactive() {
		return new KnowledgeApiException(HttpStatus.UNAUTHORIZED, "account_inactive",
				"The account is disabled or its credentials changed.");
	}

	public static KnowledgeApiException unsupportedFileType() {
		return new KnowledgeApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
				"unsupported_file_type", "Only .txt, .md and .markdown files are supported.");
	}

	public static KnowledgeApiException fileTooLarge() {
		return new KnowledgeApiException(HttpStatus.PAYLOAD_TOO_LARGE, "file_too_large",
				"The document exceeds the 64 KiB file limit.");
	}

	public static KnowledgeApiException accountStorageFull() {
		return new KnowledgeApiException(HttpStatus.CONFLICT, "account_storage_limit",
				"The account has reached its 1 MiB source-text limit.");
	}

	public static KnowledgeApiException limit(String code, String detail) {
		return new KnowledgeApiException(HttpStatus.CONFLICT, code, detail);
	}

	public static KnowledgeApiException inferenceUnavailable() {
		return new KnowledgeApiException(HttpStatus.SERVICE_UNAVAILABLE, "inference_unavailable",
				"Knowledge inference stopped after an uncertain transport result; restart is required.");
	}

	public static KnowledgeApiException invalidPagination() {
		return badRequest("invalid_pagination",
				"page must be between 0 and 100000 and size between 1 and 50.");
	}

	public HttpStatus status() {
		return status;
	}

	public String code() {
		return code;
	}

}
