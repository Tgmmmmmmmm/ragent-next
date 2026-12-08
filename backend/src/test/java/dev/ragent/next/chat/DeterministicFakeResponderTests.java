package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

class DeterministicFakeResponderTests {

	@Test
	void returnsTheSameBoundedChunksForTheSameInput() {
		ChatProperties properties = new ChatProperties(500, 2000, 8, 2,
				Duration.ZERO, Duration.ofSeconds(10), Duration.ofSeconds(15));
		DeterministicFakeResponder responder = new DeterministicFakeResponder(properties);

		List<String> first = responder.chunks("Synthetic 😀 question");
		List<String> second = responder.chunks("Synthetic 😀 question");

		assertThat(first).isEqualTo(second);
		assertThat(String.join("", first)).isEqualTo("Fake response to: Synthetic 😀 question");
		assertThat(first).allSatisfy(chunk ->
				assertThat(chunk.codePointCount(0, chunk.length())).isLessThanOrEqualTo(8));
	}

	@Test
	void rejectsOutputBeyondTheConfiguredLimit() {
		ChatProperties properties = new ChatProperties(500, 5, 8, 2,
				Duration.ZERO, Duration.ofSeconds(10), Duration.ofSeconds(15));
		DeterministicFakeResponder responder = new DeterministicFakeResponder(properties);

		assertThatThrownBy(() -> responder.chunks("bounded"))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("output limit");
	}

}
