package dev.ragent.next.identity;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

@Component
public class LoginAttemptGuard {

	static final int MAX_FAILURES = 10;
	static final Duration WINDOW = Duration.ofMinutes(10);

	private final Clock clock;
	private final ConcurrentHashMap<String, Failures> failures = new ConcurrentHashMap<>();

	public LoginAttemptGuard(Clock clock) {
		this.clock = clock;
	}

	public boolean locked(String username) {
		Failures current = failures.get(username);
		if (current == null) {
			return false;
		}
		if (expired(current, clock.instant())) {
			failures.remove(username, current);
			return false;
		}
		return current.count() >= MAX_FAILURES;
	}

	public void recordFailure(String username) {
		Instant now = clock.instant();
		failures.compute(username, (key, current) -> {
			if (current == null || expired(current, now)) {
				return new Failures(now, 1);
			}
			return new Failures(current.startedAt(), current.count() + 1);
		});
	}

	public void recordSuccess(String username) {
		failures.remove(username);
	}

	private boolean expired(Failures failures, Instant now) {
		return !now.isBefore(failures.startedAt().plus(WINDOW));
	}

	private record Failures(Instant startedAt, int count) {
	}

}
