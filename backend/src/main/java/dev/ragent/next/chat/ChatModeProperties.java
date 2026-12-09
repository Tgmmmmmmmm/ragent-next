package dev.ragent.next.chat;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("app.chat")
public record ChatModeProperties(ChatMode mode, String systemPrompt) {
}
