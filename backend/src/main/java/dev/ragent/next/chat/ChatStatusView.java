package dev.ragent.next.chat;

import java.math.BigDecimal;
import java.time.Instant;

public record ChatStatusView(
		String mode,
		boolean syntheticDataOnly,
		boolean externalProviderTransmission,
		String provider,
		String model,
		String dataPolicy,
		String authorizationState,
		Instant validFrom,
		Instant expiresAt,
		Long maxCalls,
		long usedCalls,
		Long maxInputTokensPerCall,
		Long maxOutputTokensPerCall,
		Long deadlineMs,
		BigDecimal maxCostUsd,
		BigDecimal estimatedSettledUsd,
		BigDecimal unreleasedReservationUsd,
		BigDecimal availableUsd,
		long unknownReservations,
		String actualProviderBill) {
}
