package dev.ragent.next.knowledge;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

final class KnowledgeFilePolicy {

	static final int MAX_FILE_BYTES = 64 * 1024;
	static final int MAX_ACCOUNT_BYTES = 1024 * 1024;
	static final int MAX_FILENAME_CODE_POINTS = 200;
	static final int MAX_NAME_CODE_POINTS = 200;

	private KnowledgeFilePolicy() {
	}

	static String validateName(String rawName) {
		String candidate = rawName == null ? "" : rawName;
		if (candidate.codePoints().anyMatch(KnowledgeFilePolicy::isIsoControl)) {
			throw KnowledgeApiException.badRequest("invalid_name",
					"Knowledge base name must contain 1 to 200 printable characters.");
		}
		String name = candidate.strip();
		int codePoints = name.codePointCount(0, name.length());
		if (codePoints < 1 || codePoints > MAX_NAME_CODE_POINTS) {
			throw KnowledgeApiException.badRequest("invalid_name",
					"Knowledge base name must contain 1 to 200 printable characters.");
		}
		return name;
	}

	static ValidatedFile validate(String rawFilename, byte[] content) {
		String candidate = rawFilename == null ? "" : rawFilename;
		if (candidate.codePoints().anyMatch(KnowledgeFilePolicy::isIsoControl)) {
			throw KnowledgeApiException.badRequest("invalid_filename",
					"Filename must be a bounded basename without path separators.");
		}
		String filename = candidate.strip();
		int nameCodePoints = filename.codePointCount(0, filename.length());
		if (nameCodePoints < 1 || nameCodePoints > MAX_FILENAME_CODE_POINTS
				|| filename.indexOf('/') >= 0 || filename.indexOf('\\') >= 0
				|| filename.equals(".") || filename.equals("..")) {
			throw KnowledgeApiException.badRequest("invalid_filename",
					"Filename must be a bounded basename without path separators.");
		}
		String contentType = contentType(filename);
		if (content == null || content.length == 0) {
			throw KnowledgeApiException.badRequest("empty_file",
					"The uploaded file must not be empty.");
		}
		if (content.length > MAX_FILE_BYTES) {
			throw KnowledgeApiException.fileTooLarge();
		}
		String text = decodeStrictUtf8(content);
		if (text.startsWith("\uFEFF")) {
			text = text.substring(1);
		}
		if (text.isBlank()) {
			throw KnowledgeApiException.badRequest("empty_file",
					"The uploaded file must contain non-whitespace text.");
		}
		for (int index = 0; index < text.length(); ) {
			int codePoint = text.codePointAt(index);
			if (isForbiddenContentControl(codePoint)) {
				throw KnowledgeApiException.badRequest("invalid_text",
						"The uploaded file contains unsupported control characters.");
			}
			index += Character.charCount(codePoint);
		}
		return new ValidatedFile(filename, contentType, content.clone(), text,
				sha256(content));
	}

	private static String contentType(String filename) {
		String lower = filename.toLowerCase(Locale.ROOT);
		if (lower.endsWith(".txt")) {
			return "text/plain";
		}
		if (lower.endsWith(".md") || lower.endsWith(".markdown")) {
			return "text/markdown";
		}
		throw KnowledgeApiException.unsupportedFileType();
	}

	private static String decodeStrictUtf8(byte[] content) {
		try {
			var decoder = StandardCharsets.UTF_8.newDecoder()
				.onMalformedInput(CodingErrorAction.REPORT)
				.onUnmappableCharacter(CodingErrorAction.REPORT);
			return decoder.decode(ByteBuffer.wrap(content)).toString();
		}
		catch (CharacterCodingException exception) {
			throw KnowledgeApiException.badRequest("invalid_utf8",
					"The uploaded file is not valid UTF-8.");
		}
	}

	private static boolean isIsoControl(int codePoint) {
		return Character.getType(codePoint) == Character.CONTROL;
	}

	private static boolean isForbiddenContentControl(int codePoint) {
		if (codePoint == '\t' || codePoint == '\n' || codePoint == '\r') {
			return false;
		}
		return Character.getType(codePoint) == Character.CONTROL;
	}

	private static String sha256(byte[] content) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
		}
		catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException("SHA-256 is not available", exception);
		}
	}

	record ValidatedFile(String filename, String contentType, byte[] bytes, String text,
			String sha256) {
	}

}
