package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ChatCapacityLimiterTests {

	@Test
	void rejectsWorkBeyondTheConfiguredConcurrency() {
		ChatCapacityLimiter limiter = new ChatCapacityLimiter();

		assertThat(limiter.tryAcquire(2)).isTrue();
		assertThat(limiter.tryAcquire(2)).isTrue();
		assertThat(limiter.tryAcquire(2)).isFalse();

		limiter.release();
		assertThat(limiter.tryAcquire(2)).isTrue();
	}

}
