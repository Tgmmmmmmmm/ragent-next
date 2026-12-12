package dev.ragent.next.lifecycle;

public interface RuntimeExecutionGuard {

	Permit acquire();

	interface Permit extends AutoCloseable {

		@Override
		void close();
	}
}
