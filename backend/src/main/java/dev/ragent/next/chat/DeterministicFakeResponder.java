package dev.ragent.next.chat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import org.springframework.stereotype.Component;

@Component
public class DeterministicFakeResponder {

	private static final String PREFIX = "Fake response to: ";

	private final ChatProperties properties;

	public DeterministicFakeResponder(ChatProperties properties) {
		this.properties = properties;
	}

	public List<String> chunks(String message, List<ChatStore.TurnRecord> history) {
		return chunksForResponse(message, history, PREFIX + message);
	}

	public List<String> chunks(String message, List<ChatStore.TurnRecord> history,
			List<RagEvidence> evidence) {
		String response = evidence.isEmpty()
				? PREFIX + message
				: "Synthetic grounded answer [1]: " + truncate(evidence.getFirst().text(), 180);
		return chunksForResponse(message, history, response);
	}

	private List<String> chunksForResponse(String message, List<ChatStore.TurnRecord> history,
			String response) {
		if (!history.isEmpty()) {
			ChatStore.TurnRecord latest = history.get(history.size() - 1);
			response += " | history=" + history.size()
					+ " latest=" + truncate(latest.userMessage(), 40)
					+ " digest=" + historyDigest(history);
		}
		int responseLength = response.codePointCount(0, response.length());
		if (responseLength > properties.maxOutputCodePoints()) {
			throw new IllegalStateException("Fake response exceeded the configured output limit");
		}

		List<String> chunks = new ArrayList<>();
		int start = 0;
		while (start < response.length()) {
			int end = response.offsetByCodePoints(start,
					Math.min(properties.chunkCodePoints(), response.codePointCount(start, response.length())));
			chunks.add(response.substring(start, end));
			start = end;
		}
		if (chunks.isEmpty()) {
			throw new IllegalStateException("Fake response must not be empty");
		}
		return List.copyOf(chunks);
	}

	private String truncate(String value, int codePoints) {
		int length = value.codePointCount(0, value.length());
		if (length <= codePoints) {
			return value;
		}
		return value.substring(0, value.offsetByCodePoints(0, codePoints)) + "…";
	}

	private String historyDigest(List<ChatStore.TurnRecord> history) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			for (ChatStore.TurnRecord turn : history) {
				digest.update(turn.userMessage().getBytes(StandardCharsets.UTF_8));
				digest.update((byte) 0);
				digest.update(turn.assistantMessage().getBytes(StandardCharsets.UTF_8));
				digest.update((byte) 0);
			}
			return HexFormat.of().formatHex(digest.digest(), 0, 6);
		}
		catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException("SHA-256 is not available", exception);
		}
	}

}
