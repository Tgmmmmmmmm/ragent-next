package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;

import org.junit.jupiter.api.Test;

class ChatModelConfigurationTests {

	@Test
	void liveModeRejectsMoreThanOneExecutionWorker() {
		ChatProperties chatProperties = mock(ChatProperties.class);
		when(chatProperties.maxConcurrent()).thenReturn(2);

		assertThatThrownBy(() -> new ChatModelConfiguration().chatModelClient(
				new ChatModeProperties(ChatMode.LIVE, "Synthetic system prompt."), null, null,
				chatProperties, new ChatUiProperties(Duration.ofSeconds(15)), null, null))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("max-concurrent=1");
	}

	@Test
	void fakeAndStubModesCannotExceedTheStandardProxyTimeout() {
		ChatProperties chatProperties = new ChatProperties(500, 2000, 32, 1, 32, 20, 40, 640,
				1280, 50000, Duration.ZERO, Duration.ofSeconds(10), Duration.ofSeconds(20),
				Duration.ofMinutes(30), Duration.ofSeconds(60));

		assertThatThrownBy(() -> new ChatModelConfiguration().chatModelClient(
				new ChatModeProperties(ChatMode.FAKE, "Synthetic system prompt."), null, null,
				chatProperties, new ChatUiProperties(Duration.ofSeconds(15)), null, null))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("20 second proxy timeout");
	}

}
