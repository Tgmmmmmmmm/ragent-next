package dev.ragent.next.chat;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("app.chat.live")
public record LiveModelProperties(String grantFile, String apiKeyFile) {
}
