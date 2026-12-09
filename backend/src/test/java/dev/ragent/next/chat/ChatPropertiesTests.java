package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.time.Duration;

import org.junit.jupiter.api.Test;

class ChatPropertiesTests {

	@Test
	void acceptsTheApprovedCombination() {
		assertThatCode(() -> properties(Duration.ofSeconds(10), Duration.ofSeconds(15), 50000))
			.doesNotThrowAnyException();
	}

	@Test
	void rejectsNonIncreasingExecutionTimeouts() {
		assertThatIllegalArgumentException()
			.isThrownBy(() -> properties(Duration.ofSeconds(15), Duration.ofSeconds(15), 50000));
	}

	@Test
	void acceptsTheApprovedLiveTimeoutCombination() {
		assertThatCode(() -> properties(Duration.ofSeconds(30), Duration.ofSeconds(35), 50000))
			.doesNotThrowAnyException();
	}

	@Test
	void rejectsHistoryOrGlobalCapacityBelowTheApprovedTurnBoundary() {
		assertThatIllegalArgumentException()
			.isThrownBy(() -> properties(Duration.ofSeconds(10), Duration.ofSeconds(15), 49999));

		assertThatIllegalArgumentException().isThrownBy(() -> new ChatProperties(
				500, 2000, 32, 2, 32, 20, 40, 19, 1280, 50000,
				Duration.ZERO, Duration.ofSeconds(10), Duration.ofSeconds(15),
				Duration.ofMinutes(30), Duration.ofSeconds(60)));
	}

	private ChatProperties properties(Duration deadline, Duration emissionTimeout, int historyCodePoints) {
		return new ChatProperties(500, 2000, 32, 2, 32, 20, 40, 640, 1280, historyCodePoints,
				Duration.ZERO, deadline, emissionTimeout, Duration.ofMinutes(30), Duration.ofSeconds(60));
	}

}
