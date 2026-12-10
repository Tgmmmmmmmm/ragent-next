package dev.ragent.next.chat;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("!test")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
final class InstanceRuntimeLifecycle implements SmartLifecycle {

	private static final Logger log = LoggerFactory.getLogger(InstanceRuntimeLifecycle.class);

	private final SingleInstanceGuard instanceGuard;
	private final ChatService chatService;
	private final Duration shutdownTimeout;
	private volatile boolean running;

	InstanceRuntimeLifecycle(SingleInstanceGuard instanceGuard, ChatService chatService,
			@Value("${app.runtime.shutdown-timeout:5s}") Duration shutdownTimeout) {
		this.instanceGuard = instanceGuard;
		this.chatService = chatService;
		this.shutdownTimeout = shutdownTimeout;
	}

	@Override
	public void start() {
		running = true;
	}

	@Override
	public void stop() {
		if (!running) {
			return;
		}
		long deadlineNanos = System.nanoTime() + shutdownTimeout.toNanos();
		boolean permitsQuiesced = instanceGuard.beginShutdown(deadlineNanos);
		boolean drained = chatService.shutdownAndAwait(deadlineNanos);
		boolean released = instanceGuard.completeShutdown(drained && permitsQuiesced, deadlineNanos);
		running = false;
		if (!released) {
			log.warn("Persistent instance occupancy was preserved after abnormal shutdown");
		}
	}

	@Override
	public boolean isRunning() {
		return running;
	}

	@Override
	public int getPhase() {
		return 0;
	}
}
