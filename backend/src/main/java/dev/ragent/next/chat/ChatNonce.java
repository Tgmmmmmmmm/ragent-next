package dev.ragent.next.chat;

import java.util.List;

public record ChatNonce(
		String headerName,
		String parameterName,
		String token,
		String mode,
		boolean syntheticDataOnly,
		long streamTimeoutMs,
		List<ChatFixture> fixtures) {
}
