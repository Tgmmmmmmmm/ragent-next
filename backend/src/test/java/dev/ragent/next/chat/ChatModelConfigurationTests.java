package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

class ChatModelConfigurationTests {

	@Test
	void liveModeRejectsMoreThanOneExecutionWorker() {
		ChatProperties chatProperties = mock(ChatProperties.class);
		when(chatProperties.maxConcurrent()).thenReturn(2);

		assertThatThrownBy(() -> new ChatModelConfiguration().chatModelClient(
				new ChatModeProperties(ChatMode.LIVE, "Synthetic system prompt."), null, null,
				chatProperties, null, null))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("max-concurrent=1");
	}

}
