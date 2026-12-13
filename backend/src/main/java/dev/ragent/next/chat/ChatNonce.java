package dev.ragent.next.chat;

import java.util.List;

public record ChatNonce(
		String headerName,
		String parameterName,
		String token,
		String mode,
		boolean syntheticDataOnly,
		boolean externalProviderTransmission,
		String provider,
		String model,
		String dataPolicy,
		long streamTimeoutMs,
		int maxInputCodePoints,
		int ragMaxQueryCodePoints,
		int maxOutputCodePoints,
		List<ChatFixture> fixtures) {
}
