package dev.ragent.next.identity;

import java.util.UUID;

public record AccountRecord(UUID id, String username, String passwordHash, boolean enabled,
		int sessionVersion) {
}
