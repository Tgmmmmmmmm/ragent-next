package dev.ragent.next.chat;

import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.stereotype.Component;

@Component
public class ChatCapacityLimiter {

	private final AtomicInteger activeStreams = new AtomicInteger();

	public boolean tryAcquire(int maximum) {
		int active = activeStreams.incrementAndGet();
		if (active > maximum) {
			activeStreams.decrementAndGet();
			return false;
		}
		return true;
	}

	public void release() {
		activeStreams.updateAndGet(active -> Math.max(0, active - 1));
	}

}
