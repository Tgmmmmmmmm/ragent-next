package dev.ragent.next.chat;

import java.math.BigDecimal;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("app.chat.stub")
public record StubModelProperties(
		String baseUrl,
		String allowedHost,
		String model,
		String dummyKey,
		String grantKey,
		int maxCalls,
		int maxInputTokens,
		int maxOutputTokens,
		BigDecimal maxCostUsd,
		BigDecimal inputUsdPerToken,
		BigDecimal outputUsdPerToken,
		Duration connectTimeout,
		Duration responseTimeout) {
}
