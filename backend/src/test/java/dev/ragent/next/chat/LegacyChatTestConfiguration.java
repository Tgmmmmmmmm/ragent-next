package dev.ragent.next.chat;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

@TestConfiguration
class LegacyChatTestConfiguration {

	@Bean
	@Primary
	ChatStore legacyChatStore(ChatProperties properties) {
		return new InMemoryChatStore(properties);
	}

}
