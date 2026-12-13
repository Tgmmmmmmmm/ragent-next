package dev.ragent.next.chat;

import java.time.Instant;
import java.util.List;

public record TurnView(int sequence, String userMessage, String assistantMessage, Instant createdAt,
		List<TurnCitationView> citations) {

	public TurnView(int sequence, String userMessage, String assistantMessage, Instant createdAt) {
		this(sequence, userMessage, assistantMessage, createdAt, List.of());
	}
}
