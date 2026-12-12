package dev.ragent.next.identity;

import java.math.BigDecimal;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("app.maintenance")
public record AccountMaintenanceProperties(
		String command,
		String username,
		String instanceId,
		String grantKey,
		String budgetScope,
		String validFrom,
		String expiresAt,
		Integer maxCalls,
		Integer maxInputTokens,
		Integer maxOutputTokens,
		Integer deadlineMs,
		BigDecimal maxCostUsd,
		Boolean ragAllowed,
		Integer additionalCalls,
		BigDecimal additionalCostUsd,
		String attemptId,
		Integer inputTokens,
		Integer outputTokens,
		Integer cachedInputTokens,
		String evidence,
		String stateReason) {
}
