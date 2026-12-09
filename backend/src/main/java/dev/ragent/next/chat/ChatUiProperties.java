package dev.ragent.next.chat;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("app.chat.ui")
public record ChatUiProperties(Duration streamTimeout) {

	public ChatUiProperties {
		if (streamTimeout == null || !streamTimeout.isPositive()) {
			throw new IllegalArgumentException("app.chat.ui.stream-timeout must be positive");
		}
	}
}
