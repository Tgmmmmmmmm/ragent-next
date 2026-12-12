package dev.ragent.next.knowledge;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

final class KnowledgeInferenceGate implements KnowledgeEmbeddingClient {

	private final KnowledgeEmbeddingClient delegate;
	private final Clock clock;
	private final Duration waitTimeout;
	private final ReentrantLock capacity = new ReentrantLock(true);
	private volatile boolean poisoned;

	KnowledgeInferenceGate(KnowledgeEmbeddingClient delegate, Clock clock, Duration waitTimeout) {
		this.delegate = delegate;
		this.clock = clock;
		this.waitTimeout = waitTimeout;
	}

	@Override
	public EmbeddingResult embed(List<String> inputs) {
		return embed(inputs, clock.instant().plus(waitTimeout));
	}

	@Override
	public EmbeddingResult embed(List<String> inputs, Instant deadline) {
		if (poisoned) {
			throw KnowledgeApiException.inferenceUnavailable();
		}
		Instant effectiveDeadline = deadline == null ? clock.instant().plus(waitTimeout) : deadline;
		Duration remaining = Duration.between(clock.instant(), effectiveDeadline);
		boolean acquired;
		try {
			acquired = remaining.isPositive()
					&& capacity.tryLock(remaining.toNanos(), TimeUnit.NANOSECONDS);
		}
		catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return failBusy();
		}
		if (!acquired) {
			return failBusy();
		}
		if (poisoned) {
			capacity.unlock();
			throw KnowledgeApiException.inferenceUnavailable();
		}
		boolean uncertain = false;
		try {
			return delegate.embed(inputs, effectiveDeadline);
		}
		catch (OllamaInferenceUncertainException exception) {
			uncertain = true;
			poisoned = true;
			throw KnowledgeApiException.inferenceUnavailable();
		}
		finally {
			if (!uncertain) {
				capacity.unlock();
			}
		}
	}

	@Override
	public Identity identity() {
		return delegate.identity();
	}

	private static EmbeddingResult failBusy() {
		throw KnowledgeApiException.limit("inference_busy",
				"Knowledge inference capacity is busy; retry later.");
	}
}
