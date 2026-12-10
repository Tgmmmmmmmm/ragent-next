package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.time.Duration;

import org.junit.jupiter.api.Test;

class ChatPropertiesTests {

	@Test
	void acceptsTheApprovedCombination() {
		assertThatCode(() -> properties(Duration.ofSeconds(10), Duration.ofSeconds(15), 480000))
			.doesNotThrowAnyException();
	}

	@Test
	void rejectsNonIncreasingExecutionTimeouts() {
		assertThatIllegalArgumentException()
			.isThrownBy(() -> properties(Duration.ofSeconds(15), Duration.ofSeconds(15), 480000));
	}

	@Test
	void acceptsTheApprovedLiveTimeoutCombination() {
		assertThatCode(() -> properties(Duration.ofSeconds(30), Duration.ofSeconds(35), 480000))
			.doesNotThrowAnyException();
	}

	@Test
	void rejectsHistoryOrGlobalCapacityBelowTheApprovedTurnBoundary() {
		assertThatIllegalArgumentException()
			.isThrownBy(() -> properties(Duration.ofSeconds(10), Duration.ofSeconds(15), 479999));

		assertThatIllegalArgumentException().isThrownBy(() -> new ChatProperties(
				8000, 16000, 32768, 4096, 32, 2, 32, 20, 40, 19, 1280, 480000,
				Duration.ZERO, Duration.ofSeconds(10), Duration.ofSeconds(15)));
	}

	private ChatProperties properties(Duration deadline, Duration emissionTimeout, int historyCodePoints) {
		return new ChatProperties(8000, 16000, 32768, 4096, 32, 2, 32, 20, 40, 640, 1280,
				historyCodePoints, Duration.ZERO, deadline, emissionTimeout);
	}

}
