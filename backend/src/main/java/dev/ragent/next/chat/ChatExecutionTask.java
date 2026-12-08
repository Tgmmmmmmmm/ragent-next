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
	private boolean cancellationRequested;
	private boolean exitHandled;

	ChatExecutionTask(Runnable work, Runnable afterExit, ChatCapacityLimiter capacity) {
		this.work = work;
		this.afterExit = afterExit;
		this.capacity = capacity;
	}

	void submitted(Future<?> submittedFuture) {
		boolean cancelBeforeStart = false;
		synchronized (lock) {
			if (submitted) {
				throw new IllegalStateException("Chat task was submitted more than once");
			}
			future = submittedFuture;
			submitted = true;
			if (cancellationRequested && state == State.NEW) {
				state = State.CANCELLED;
				cancelBeforeStart = true;
			}
		}
		if (cancelBeforeStart) {
			submittedFuture.cancel(false);
			finishExit();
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
		boolean cancelBeforeStart = false;
		boolean interruptRunning = false;
		Future<?> activeFuture;
		synchronized (lock) {
			cancellationRequested = true;
			activeFuture = future;
			if (submitted && state == State.NEW) {
				state = State.CANCELLED;
				cancelBeforeStart = true;
			}
			else if (state == State.RUNNING) {
				interruptRunning = true;
			}
		}
		if (cancelBeforeStart && activeFuture != null) {
			activeFuture.cancel(false);
			finishExit();
		}
		else if (interruptRunning && activeFuture != null) {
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
