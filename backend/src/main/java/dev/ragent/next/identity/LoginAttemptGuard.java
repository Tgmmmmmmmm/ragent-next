package dev.ragent.next.identity;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.stereotype.Component;

@Component
public class LoginAttemptGuard {

	static final int MAX_ATTEMPTS = 10;
	static final int MAX_TRACKED_USERNAMES = 1024;
	static final Duration WINDOW = Duration.ofMinutes(10);

	private final Clock clock;
	private final LinkedHashMap<String, AttemptWindow> attempts = new LinkedHashMap<>();

	public LoginAttemptGuard(Clock clock) {
		this.clock = clock;
	}

	public synchronized boolean beginAttempt(String username) {
		Instant now = clock.instant();
		pruneExpired(now);
		AttemptWindow current = attempts.get(username);
		if (current != null) {
			if (current.count() >= MAX_ATTEMPTS) {
				return false;
			}
			attempts.put(username, new AttemptWindow(current.startedAt(), current.count() + 1));
			return true;
		}
		if (attempts.size() >= MAX_TRACKED_USERNAMES) {
			return false;
		}
		attempts.put(username, new AttemptWindow(now, 1));
		return true;
	}

	public synchronized void recordSuccess(String username) {
		attempts.remove(username);
	}

	public synchronized boolean locked(String username) {
		pruneExpired(clock.instant());
		AttemptWindow current = attempts.get(username);
		return current != null && current.count() >= MAX_ATTEMPTS;
	}

	synchronized int trackedUsernames() {
		pruneExpired(clock.instant());
		return attempts.size();
	}

	private void pruneExpired(Instant now) {
		Iterator<Map.Entry<String, AttemptWindow>> iterator = attempts.entrySet().iterator();
		while (iterator.hasNext()) {
			Map.Entry<String, AttemptWindow> entry = iterator.next();
			if (!now.isBefore(entry.getValue().startedAt().plus(WINDOW))) {
				iterator.remove();
			}
		}
	}

	private record AttemptWindow(Instant startedAt, int count) {
	}

}
