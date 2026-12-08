package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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
	void cancellationBeforeStartKeepsTheLeaseUntilTheTaskActuallyExits() throws Exception {
		ChatCapacityLimiter capacity = new ChatCapacityLimiter();
		assertThat(capacity.tryAcquire(1)).isTrue();
		CountDownLatch exited = new CountDownLatch(1);
		ChatExecutionTask task = new ChatExecutionTask(() -> {
			assertThat(Thread.currentThread().isInterrupted()).isFalse();
		}, exited::countDown, capacity);
		task.cancel();
		FutureTask<Void> future = new FutureTask<>(task, null);
		task.submitted(future);
		assertThat(capacity.tryAcquire(1)).isFalse();
		ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			executor.execute(future);
			assertThat(exited.await(2, TimeUnit.SECONDS)).isTrue();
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
			executor.shutdownNow();
		}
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
