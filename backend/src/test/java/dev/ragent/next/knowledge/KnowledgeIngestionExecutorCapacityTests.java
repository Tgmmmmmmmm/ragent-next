package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

class KnowledgeIngestionExecutorCapacityTests {

	@Test
	void queueHandoffSlotAcceptsAReplacementAfterPermitRelease() throws Exception {
		int slots = KnowledgeIngestionService.MAX_PENDING_INGESTIONS + 1;
		Semaphore availableSlots = new Semaphore(slots, true);
		ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
				new ArrayBlockingQueue<>(slots), new ThreadPoolExecutor.AbortPolicy());
		CountDownLatch running = new CountDownLatch(1);
		CountDownLatch permitReleased = new CountDownLatch(1);
		CountDownLatch finish = new CountDownLatch(1);
		try {
			assertThat(availableSlots.tryAcquire()).isTrue();
			executor.execute(() -> {
				running.countDown();
				try {
					permitReleased.await();
				}
				catch (InterruptedException exception) {
					Thread.currentThread().interrupt();
				}
				availableSlots.release();
				try {
					finish.await();
				}
				catch (InterruptedException exception) {
					Thread.currentThread().interrupt();
				}
			});
			running.await();
			for (int index = 0; index < KnowledgeIngestionService.MAX_PENDING_INGESTIONS; index++) {
				assertThat(availableSlots.tryAcquire()).isTrue();
				executor.execute(() -> availableSlots.release());
			}
			permitReleased.countDown();
			while (availableSlots.availablePermits() == 0) {
				Thread.onSpinWait();
			}
			assertThat(availableSlots.tryAcquire()).isTrue();

			assertThatCode(() -> executor.execute(() -> availableSlots.release()))
				.doesNotThrowAnyException();
		}
		finally {
			finish.countDown();
			executor.shutdownNow();
			executor.awaitTermination(5, TimeUnit.SECONDS);
		}
	}
}
