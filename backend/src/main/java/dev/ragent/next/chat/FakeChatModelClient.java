package dev.ragent.next.chat;

import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

final class FakeChatModelClient implements ChatModelClient {

	private final DeterministicFakeResponder responder;

	FakeChatModelClient(DeterministicFakeResponder responder) {
		this.responder = responder;
	}

	@Override
	public ChatModelCall start(ChatModelRequest request, Duration timeout) {
		return new FakeCall(request);
	}

	private final class FakeCall implements ChatModelCall {

		private final ChatModelRequest request;
		private final AtomicBoolean closed = new AtomicBoolean();
		private Iterator<String> chunks;
		private boolean failed;
		private boolean completed;

		private FakeCall(ChatModelRequest request) {
			this.request = request;
		}

		@Override
		public ChatModelEvent next(Duration timeout) {
			if (closed.get()) {
				return new Failed(FailureKind.FAILED);
			}
			if (failed) {
				throw new IllegalStateException("Fake model call is already failed");
			}
			if (completed) {
				return new Failed(FailureKind.FAILED);
			}
			if (chunks == null) {
				try {
					chunks = (request.evidence().isEmpty()
							? responder.chunks(request.message(), request.history())
							: responder.chunks(request.message(), request.history(),
									request.evidence()))
						.iterator();
				}
				catch (RuntimeException exception) {
					failed = true;
					return new Failed(FailureKind.FAILED);
				}
			}
			if (chunks.hasNext()) {
				return new Text(chunks.next());
			}
			completed = true;
			return new Completed(Usage.unknown());
		}

		@Override
		public void awaitTransportExit() {
			// The deterministic Fake has no external transport.
		}

		@Override
		public void close() {
			closed.set(true);
		}
	}
}
