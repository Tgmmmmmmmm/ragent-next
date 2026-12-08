package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class ChatExecutionTaskTests {

	@Test
	void abortBeforeStartReleasesCapacityExactlyOnce() {
		ChatCapacityLimiter capacity = new ChatCapacityLimiter();
		assertThat(capacity.tryAcquire(1)).isTrue();
		AtomicBoolean worked = new AtomicBoolean();
		AtomicBoolean exited = new AtomicBoolean();
		ChatExecutionTask task = new ChatExecutionTask(
				() -> worked.set(true),
				() -> exited.set(true),
				capacity);
		FutureTask<Void> future = new FutureTask<>(task, null);
		task.submitted(future);

		task.abort();

		assertThat(future.isCancelled()).isTrue();
		assertThat(worked).isFalse();
		assertThat(exited).isTrue();
		assertThat(capacity.tryAcquire(1)).isTrue();
		capacity.release();
	}

	@Test
	void cancellationBeforeFutureRegistrationSkipsWorkAndReleasesCapacityExactlyOnce() {
		ChatCapacityLimiter capacity = new ChatCapacityLimiter();
		assertThat(capacity.tryAcquire(1)).isTrue();
		AtomicBoolean worked = new AtomicBoolean();
		AtomicInteger exits = new AtomicInteger();
		ChatExecutionTask task = new ChatExecutionTask(() -> worked.set(true), exits::incrementAndGet, capacity);
		task.cancel();
		task.cancel();
		FutureTask<Void> future = new FutureTask<>(task, null);
		task.submitted(future);

		assertThat(future.isCancelled()).isTrue();
		assertThat(worked).isFalse();
		assertThat(exits).hasValue(1);
		assertThat(capacity.tryAcquire(1)).isTrue();
		capacity.release();
	}

	@Test
	void cancellationAfterStartWaitsForWorkerExitBeforeCapacityRelease() throws Exception {
		ChatCapacityLimiter capacity = new ChatCapacityLimiter();
		assertThat(capacity.tryAcquire(1)).isTrue();
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch exited = new CountDownLatch(1);
		CountDownLatch neverReleased = new CountDownLatch(1);
		AtomicBoolean interrupted = new AtomicBoolean();
		ChatExecutionTask task = new ChatExecutionTask(() -> {
			started.countDown();
			try {
				neverReleased.await();
			}
			catch (InterruptedException exception) {
				interrupted.set(true);
				Thread.currentThread().interrupt();
			}
		}, exited::countDown, capacity);
		FutureTask<Void> future = new FutureTask<>(task, null);
		task.submitted(future);
		ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			executor.execute(future);
			assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();

			task.cancel();

			assertThat(exited.await(2, TimeUnit.SECONDS)).isTrue();
			assertThat(interrupted).isTrue();
			boolean reacquired = false;
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
			while (!reacquired && System.nanoTime() < deadline) {
				reacquired = capacity.tryAcquire(1);
				if (!reacquired) {
					Thread.sleep(5);
				}
			}
			assertThat(reacquired).isTrue();
			capacity.release();
		}
		finally {
			neverReleased.countDown();
			executor.shutdownNow();
		}
	}

}
