package dev.ragent.next.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

class LoginAttemptGuardTests {

	@Test
	void concurrentAttemptsCannotExceedTheHardBoundary() throws Exception {
		LoginAttemptGuard guard = new LoginAttemptGuard(new MutableClock());
		ExecutorService executor = Executors.newFixedThreadPool(20);
		CountDownLatch start = new CountDownLatch(1);
		try {
			List<Future<Boolean>> results = new ArrayList<>();
			for (int index = 0; index < 20; index++) {
				results.add(executor.submit(() -> {
					start.await(2, TimeUnit.SECONDS);
					return guard.beginAttempt("concurrent-user");
				}));
			}
			start.countDown();
			long admitted = 0;
			for (Future<Boolean> result : results) {
				if (result.get(5, TimeUnit.SECONDS)) {
					admitted++;
				}
			}
			assertThat(admitted).isEqualTo(LoginAttemptGuard.MAX_ATTEMPTS);
			assertThat(guard.locked("concurrent-user")).isTrue();
		}
		finally {
			executor.shutdownNow();
		}
	}

	@Test
	void successfulLoginClearsTheWindowAndExpiredWindowsAreReclaimed() {
		MutableClock clock = new MutableClock();
		LoginAttemptGuard guard = new LoginAttemptGuard(clock);

		for (int attempt = 0; attempt < 9; attempt++) {
			assertThat(guard.beginAttempt("recoverable")).isTrue();
		}
		guard.recordSuccess("recoverable");
		assertThat(guard.beginAttempt("recoverable")).isTrue();
		guard.recordSuccess("recoverable");

		for (int index = 0; index < LoginAttemptGuard.MAX_TRACKED_USERNAMES; index++) {
			assertThat(guard.beginAttempt("user-" + index)).isTrue();
		}
		assertThat(guard.trackedUsernames()).isEqualTo(LoginAttemptGuard.MAX_TRACKED_USERNAMES);
		assertThat(guard.beginAttempt("overflow-user")).isFalse();

		clock.advance(LoginAttemptGuard.WINDOW.plusSeconds(1));
		assertThat(guard.beginAttempt("after-window")).isTrue();
		assertThat(guard.trackedUsernames()).isEqualTo(1);
	}

	private static final class MutableClock extends Clock {

		private final AtomicReference<Instant> current = new AtomicReference<>(
				Instant.parse("2026-12-10T00:00:00Z"));

		private void advance(Duration duration) {
			current.updateAndGet(value -> value.plus(duration));
		}

		@Override
		public ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}

		@Override
		public Instant instant() {
			return current.get();
		}

	}

}
