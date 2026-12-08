package dev.ragent.next.chat;

import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Component;

@Component
public class DeterministicFakeResponder {

	private static final String PREFIX = "Fake response to: ";

	private final ChatProperties properties;

	public DeterministicFakeResponder(ChatProperties properties) {
		this.properties = properties;
	}

	public List<String> chunks(String message) {
		String response = PREFIX + message;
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

}
