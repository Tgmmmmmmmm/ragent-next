package dev.ragent.next.lifecycle;

public interface ExecutionDrain {

	boolean shutdownAndAwait(long deadlineNanos);
}
