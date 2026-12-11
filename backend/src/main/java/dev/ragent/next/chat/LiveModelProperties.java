package dev.ragent.next.chat;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("app.chat.live")
public record LiveModelProperties(
		String apiKeyFile,
		String grantKey,
		String egressMode,
		Duration connectTimeout,
		Duration responseTimeout) {
}
