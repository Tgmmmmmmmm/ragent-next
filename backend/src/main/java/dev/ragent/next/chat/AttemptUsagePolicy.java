package dev.ragent.next.chat;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;

final class AttemptUsagePolicy {

	private AttemptUsagePolicy() {
	}

	static AppliedUsage apply(Integer inputTokens, Integer outputTokens, Integer cachedInputTokens,
			long reservedInputTokens, int reservedOutputTokens, BigDecimal reservedCost,
			BigDecimal cacheHitRate, BigDecimal cacheMissRate, BigDecimal outputRate) {
		int cached = cachedInputTokens == null ? 0 : cachedInputTokens;
		if (inputTokens == null || outputTokens == null
				|| inputTokens < 0 || outputTokens < 0
				|| cached < 0 || cached > inputTokens) {
			throw new IllegalArgumentException("Usage evidence is invalid");
		}
		BigDecimal actualCost = cost(cacheHitRate, cacheMissRate, inputTokens,
				cached, outputRate, outputTokens);
		boolean withinReservation = inputTokens <= reservedInputTokens
				&& outputTokens <= reservedOutputTokens
				&& actualCost.compareTo(reservedCost) <= 0;
		return new AppliedUsage(inputTokens, outputTokens, cached, actualCost,
				withinReservation);
	}

	static BigDecimal cost(BigDecimal cacheHitRate, BigDecimal cacheMissRate, int inputTokens,
			int cachedInputTokens, BigDecimal outputRate, int outputTokens) {
		BigDecimal cached = cacheHitRate.multiply(BigDecimal.valueOf(cachedInputTokens),
				MathContext.DECIMAL128);
		BigDecimal uncached = cacheMissRate.multiply(
				BigDecimal.valueOf(inputTokens - cachedInputTokens), MathContext.DECIMAL128);
		BigDecimal output = outputRate.multiply(BigDecimal.valueOf(outputTokens),
				MathContext.DECIMAL128);
		return cached.add(uncached, MathContext.DECIMAL128)
			.add(output, MathContext.DECIMAL128)
			.setScale(12, RoundingMode.CEILING);
	}

	record AppliedUsage(int inputTokens, int outputTokens, int cachedInputTokens,
			BigDecimal actualCost, boolean withinReservation) {
	}
}
