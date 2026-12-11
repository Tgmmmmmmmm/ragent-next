package dev.ragent.next.chat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

final class LiveApiKeyLoader {

	private static final long MAX_SECRET_BYTES = 8192;

	String load(String apiKeyFile) {
		if (apiKeyFile == null || apiKeyFile.isBlank()) {
			throw new IllegalStateException("Live mode requires a read-only API key file");
		}
		Path path = Path.of(apiKeyFile);
		try {
			if (Files.size(path) > MAX_SECRET_BYTES) {
				throw new IllegalStateException("Live API key file is too large");
			}
			String value = Files.readString(path, StandardCharsets.UTF_8).strip();
			if (value.isEmpty() || value.chars().anyMatch(Character::isWhitespace)) {
				throw new IllegalStateException("Live API key file is invalid");
			}
			return value;
		}
		catch (IOException exception) {
			throw new IllegalStateException("Live API key file cannot be read", exception);
		}
	}
}
