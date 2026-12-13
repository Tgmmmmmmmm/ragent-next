package dev.ragent.next.chat;

import java.time.Duration;
import java.util.List;

interface ChatModelClient {

	int MAX_PROVIDER_REQUEST_BYTES = 128 * 1024;

	ChatModelCall start(ChatModelRequest request, Duration timeout);

	default ChatModelCall start(PreparedRequest request, Duration timeout) {
		return start(request.request(), timeout);
	}

	default PreparedRequest prepare(ChatModelRequest request, int maxInputTokens) {
		ModelContextSelector.Selection selection = ModelContextSelector.select(
				dispatchProfile().systemPrompt(), request.message(), request.history(),
				maxInputTokens);
		return new PreparedRequest(new ChatModelRequest(request.message(), selection.history(),
				request.evidence()),
				selection.estimatedInputTokens(), null);
	}

	default DispatchProfile dispatchProfile() {
		return new DispatchProfile(mode(), null, "local", "deterministic-fake", "",
				Duration.ZERO, "NONE");
	}

	default String prepareMessage(ChatRequest request, String normalizedMessage) {
		return normalizedMessage;
	}

	default ChatMode mode() {
		return ChatMode.FAKE;
	}

	default List<ChatFixture> fixtures() {
		return List.of();
	}

	record ChatModelRequest(String message, List<ChatStore.TurnRecord> history,
			List<RagEvidence> evidence) {

		ChatModelRequest(String message, List<ChatStore.TurnRecord> history) {
			this(message, history, List.of());
		}
	}

	record PreparedRequest(ChatModelRequest request, long estimatedInputTokens, byte[] body) {
	}

	record DispatchProfile(ChatMode mode, String grantKey, String provider, String model,
			String systemPrompt, Duration deadline, String dataPolicy) {

		DispatchProfile(ChatMode mode, String grantKey, String provider, String model,
				String systemPrompt) {
			this(mode, grantKey, provider, model, systemPrompt, Duration.ofSeconds(30),
					mode == ChatMode.STUB ? "SYNTHETIC_ONLY"
							: mode == ChatMode.LIVE ? "PRODUCT_NON_SENSITIVE" : "NONE");
		}

		boolean budgeted() {
			return grantKey != null && !grantKey.isBlank();
		}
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

	record Usage(boolean known, Integer inputTokens, Integer outputTokens,
			Integer cachedInputTokens) {

		Usage(boolean known, Integer inputTokens, Integer outputTokens) {
			this(known, inputTokens, outputTokens, null);
		}

		static Usage unknown() {
			return new Usage(false, null, null, null);
		}
	}

	enum FailureKind {
		REJECTED,
		USAGE_ANOMALY,
		UNKNOWN,
		FAILED
	}
}
