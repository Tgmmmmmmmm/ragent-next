package dev.ragent.next.chat;

import java.util.concurrent.Future;

final class ChatExecutionTask implements Runnable {

	private enum State {
		NEW,
		RUNNING,
		FINISHED,
		CANCELLED
	}

	private final Object lock = new Object();
	private final Runnable work;
	private final Runnable afterExit;
	private final ChatCapacityLimiter capacity;
	private State state = State.NEW;
	private Future<?> future;
	private boolean submitted;
	private boolean exitHandled;

	ChatExecutionTask(Runnable work, Runnable afterExit, ChatCapacityLimiter capacity) {
		this.work = work;
		this.afterExit = afterExit;
		this.capacity = capacity;
	}

	void submitted(Future<?> submittedFuture) {
		synchronized (lock) {
			if (submitted) {
				throw new IllegalStateException("Chat task was submitted more than once");
			}
			future = submittedFuture;
			submitted = true;
		}
	}

	@Override
	public void run() {
		synchronized (lock) {
			if (state != State.NEW) {
				return;
			}
			state = State.RUNNING;
		}
		try {
			work.run();
		}
		finally {
			synchronized (lock) {
				state = State.FINISHED;
			}
			finishExit();
		}
	}

	void cancel() {
		boolean interruptRunning = false;
		Future<?> activeFuture;
		synchronized (lock) {
			activeFuture = future;
			if (state == State.RUNNING) {
				interruptRunning = true;
			}
		}
		if (interruptRunning && activeFuture != null) {
			activeFuture.cancel(true);
		}
	}

	void abort() {
		Future<?> activeFuture;
		boolean cancelBeforeStart = false;
		synchronized (lock) {
			activeFuture = future;
			if (state == State.NEW) {
				state = State.CANCELLED;
				cancelBeforeStart = true;
			}
		}
		if (activeFuture != null) {
			activeFuture.cancel(false);
		}
		if (cancelBeforeStart) {
			finishExit();
		}
	}

	private void finishExit() {
		synchronized (lock) {
			if (exitHandled) {
				return;
			}
			exitHandled = true;
		}
		try {
			afterExit.run();
		}
		finally {
			capacity.release();
		}
	}

}
