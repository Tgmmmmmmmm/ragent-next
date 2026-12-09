package dev.ragent.next.chat;

import java.time.Duration;
import java.util.List;

interface ChatModelClient {

	ChatModelCall start(ChatModelRequest request, Duration timeout);

	default String prepareMessage(ChatRequest request, String normalizedMessage) {
		return normalizedMessage;
	}

	default ChatMode mode() {
		return ChatMode.FAKE;
	}

	default List<ChatFixture> fixtures() {
		return List.of();
	}

	record ChatModelRequest(String message, List<ChatStore.TurnRecord> history) {
	}

	interface ChatModelCall extends AutoCloseable {

		ChatModelEvent next(Duration timeout) throws InterruptedException;

		void awaitTransportExit() throws InterruptedException;

		@Override
		void close();
	}

	sealed interface ChatModelEvent permits Text, Completed, Failed {
	}

	record Text(String value) implements ChatModelEvent {
	}

	record Completed(Usage usage) implements ChatModelEvent {
	}

	record Failed(FailureKind kind) implements ChatModelEvent {
	}

	record Usage(boolean known, Integer inputTokens, Integer outputTokens) {

		static Usage unknown() {
			return new Usage(false, null, null);
		}
	}

	enum FailureKind {
		REJECTED,
		UNKNOWN,
		FAILED
	}
}
