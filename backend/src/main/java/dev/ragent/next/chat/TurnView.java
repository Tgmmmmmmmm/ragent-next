package dev.ragent.next.chat;

import java.time.Instant;

public record TurnView(int sequence, String userMessage, String assistantMessage, Instant createdAt) {
}
