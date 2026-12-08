package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

class DeterministicFakeResponderTests {

	@Test
	void preservesTheFirstVersionResponseAndFixedChunkBoundary() {
		ChatProperties properties = properties(2000);
		DeterministicFakeResponder responder = new DeterministicFakeResponder(properties);

		List<String> first = responder.chunks("Synthetic 😀 question", List.of());
		List<String> second = responder.chunks("Synthetic 😀 question", List.of());

		assertThat(first).isEqualTo(second);
		assertThat(String.join("", first)).isEqualTo("Fake response to: Synthetic 😀 question");
		assertThat(first).allSatisfy(chunk -> assertThat(chunk.codePointCount(0, chunk.length()))
			.isBetween(1, 32));
	}

	@Test
	void consumesSuccessfulHistoryWithoutDependingOnNaturalLanguage() {
		DeterministicFakeResponder responder = new DeterministicFakeResponder(properties(2000));
		List<ChatStore.TurnRecord> history = List.of(
				new ChatStore.TurnRecord("Synthetic first question", "First answer"),
				new ChatStore.TurnRecord("Synthetic second question", "Second answer"));

		String response = String.join("", responder.chunks("Synthetic third", history));

		assertThat(response)
			.contains("Fake response to: Synthetic third")
			.contains("history=2")
			.contains("latest=Synthetic second question")
			.contains("digest=");
		assertThat(response.codePointCount(0, response.length())).isLessThanOrEqualTo(2000);
	}

	@Test
	void rejectsOutputBeyondTheConfiguredLimit() {
		DeterministicFakeResponder responder = new DeterministicFakeResponder(properties(5));

		assertThatThrownBy(() -> responder.chunks("bounded", List.of()))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("output limit");
	}

	private ChatProperties properties(int maxOutputCodePoints) {
		return new ChatProperties(500, maxOutputCodePoints, 32, 2, 32, 1, 40, 640, 1280,
				Math.max(500 + maxOutputCodePoints, 50000), Duration.ZERO, Duration.ofSeconds(10),
				Duration.ofSeconds(15), Duration.ofMinutes(30), Duration.ofSeconds(60));
	}

}
