package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class KnowledgeInferenceGateTests {

	@Test
	void sharesOneCapacityLeaseAcrossEmbeddingCallers() throws Exception {
		BlockingEmbeddingClient delegate = new BlockingEmbeddingClient();
		KnowledgeInferenceGate gate = new KnowledgeInferenceGate(delegate, Clock.systemUTC(),
				Duration.ofSeconds(2));
		Thread first = Thread.startVirtualThread(() -> gate.embed(List.of("synthetic")));
		assertThat(delegate.entered.await(2, TimeUnit.SECONDS)).isTrue();
		try {
			assertThatThrownBy(() -> gate.embed(List.of("second"),
					Instant.now().plusMillis(100)))
				.isInstanceOf(KnowledgeApiException.class)
				.extracting(exception -> ((KnowledgeApiException) exception).code())
				.isEqualTo("inference_busy");
		}
		finally {
			delegate.release.countDown();
			first.join(2_000);
		}
		assertThat(first.isAlive()).isFalse();
		assertThat(delegate.maximumActive.get()).isEqualTo(1);
	}

	@Test
	void keepsCapacityClosedWhenTransportExitIsUncertain() {
		KnowledgeEmbeddingClient uncertain = new KnowledgeEmbeddingClient() {
			private final Identity identity = new Identity("test", "uncertain", "v1", 1024,
					"test");

			@Override
			public EmbeddingResult embed(List<String> inputs) {
				throw new OllamaInferenceUncertainException("Synthetic timeout",
						new java.net.SocketTimeoutException("synthetic"));
			}

			@Override
			public Identity identity() {
				return identity;
			}
		};
		KnowledgeInferenceGate gate = new KnowledgeInferenceGate(uncertain, Clock.systemUTC(),
				Duration.ofMillis(100));

		assertThatThrownBy(() -> gate.embed(List.of("first")))
			.isInstanceOf(KnowledgeApiException.class)
			.extracting(exception -> ((KnowledgeApiException) exception).code())
			.isEqualTo("inference_unavailable");
		assertThatThrownBy(() -> gate.embed(List.of("second")))
			.isInstanceOf(KnowledgeApiException.class)
			.extracting(exception -> ((KnowledgeApiException) exception).code())
			.isEqualTo("inference_unavailable");
	}

	private static final class BlockingEmbeddingClient implements KnowledgeEmbeddingClient {

		private final CountDownLatch entered = new CountDownLatch(1);
		private final CountDownLatch release = new CountDownLatch(1);
		private final AtomicInteger active = new AtomicInteger();
		private final AtomicInteger maximumActive = new AtomicInteger();
		private final Identity identity = new Identity("test", "blocking", "v1", 1024, "test");

		@Override
		public EmbeddingResult embed(List<String> inputs) {
			int current = active.incrementAndGet();
			maximumActive.accumulateAndGet(current, Math::max);
			entered.countDown();
			try {
				release.await();
			}
			catch (InterruptedException exception) {
				Thread.currentThread().interrupt();
			}
			finally {
				active.decrementAndGet();
			}
			return new EmbeddingResult(List.of(new float[1024]), identity);
		}

		@Override
		public Identity identity() {
			return identity;
		}
	}
}
