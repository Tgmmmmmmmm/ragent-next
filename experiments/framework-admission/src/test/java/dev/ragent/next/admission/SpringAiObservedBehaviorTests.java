package dev.ragent.next.admission;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;

@Timeout(30)
class SpringAiObservedBehaviorTests {

	@Test
	void recordsExplicitDoneRequestShapeAndTextOrder() throws Exception {
		try (var stub = DeterministicOpenAiStub.start((exchange, request) -> DeterministicOpenAiStub.sse(exchange,
				List.of(DeterministicOpenAiStub.roleChunk(), DeterministicOpenAiStub.textChunk("A"),
						DeterministicOpenAiStub.textChunk("B"), DeterministicOpenAiStub.stopChunk(),
						DeterministicOpenAiStub.usageChunk(), "[DONE]")))) {
			OpenAiChatModel model = model(stub, Duration.ofSeconds(3), 0);

			String text = model.stream(prompt()).map(SpringAiObservedBehaviorTests::text)
				.collectList()
				.block(Duration.ofSeconds(5))
				.stream()
				.reduce("", String::concat);

			assertThat(text).isEqualTo("AB");
			assertThat(stub.requestCount()).isEqualTo(1);
			assertThat(stub.requests().getFirst().method()).isEqualTo("POST");
			assertThat(stub.requests().getFirst().path()).isEqualTo("/chat/completions");
			String requestBody = stub.requests().getFirst().body();
			assertThat(requestBody).contains("\"model\":\"stub-model\"");
			assertThat(requestBody.indexOf("\"role\":\"system\""))
				.isGreaterThanOrEqualTo(0)
				.isLessThan(requestBody.indexOf("\"role\":\"user\""));
		}
	}

	@Test
	void recordsWhetherEofWithoutDoneIsAcceptedAsCompletion() throws Exception {
		try (var stub = DeterministicOpenAiStub.start((exchange, request) -> DeterministicOpenAiStub.sse(exchange,
				List.of(DeterministicOpenAiStub.roleChunk(), DeterministicOpenAiStub.textChunk("A"),
						DeterministicOpenAiStub.stopChunk())))) {
			OpenAiChatModel model = model(stub, Duration.ofSeconds(3), 0);

			List<ChatResponse> responses = model.stream(prompt()).collectList().block(Duration.ofSeconds(5));

			assertThat(responses).isNotNull().isNotEmpty();
			assertThat(responses.stream().map(SpringAiObservedBehaviorTests::text).reduce("", String::concat))
				.isEqualTo("A");
			assertThat(stub.requestCount()).isEqualTo(1);
		}
	}

	@Test
	void recordsNoRetryFor429WhenRetriesAreZero() throws Exception {
		try (var stub = DeterministicOpenAiStub.start((exchange, request) -> DeterministicOpenAiStub.fail(exchange,
				429, "rate_limit_exceeded"))) {
			OpenAiChatModel model = model(stub, Duration.ofSeconds(3), 0);

			assertThatThrownBy(() -> model.stream(prompt()).collectList().block(Duration.ofSeconds(5)))
				.isInstanceOf(RuntimeException.class);

			assertThat(stub.requestCount()).isEqualTo(1);
		}
	}

	@Test
	void recordsWhetherRedirectCreatesAnAdditionalPhysicalRequest() throws Exception {
		try (var stub = DeterministicOpenAiStub.start((exchange, request) -> {
			if (request == 1) {
				exchange.getResponseHeaders().set("Location", "/redirected");
				exchange.sendResponseHeaders(302, -1);
				return;
			}
			DeterministicOpenAiStub.sse(exchange, List.of(DeterministicOpenAiStub.roleChunk(),
					DeterministicOpenAiStub.textChunk("R"), DeterministicOpenAiStub.stopChunk(), "[DONE]"));
		})) {
			OpenAiChatModel model = model(stub, Duration.ofSeconds(3), 0);

			try {
				model.stream(prompt()).collectList().block(Duration.ofSeconds(5));
			}
			catch (RuntimeException exception) {
				// The observation is the physical request count, not whether redirects are accepted.
			}

			assertThat(stub.requestCount()).isEqualTo(2);
		}
	}

	@Test
	void recordsWhetherDisposingTheStreamClosesTheTransport() throws Exception {
		try (var stub = BlockingOpenAiServer.start(
				List.of(DeterministicOpenAiStub.roleChunk(), DeterministicOpenAiStub.textChunk("A")))) {
			OpenAiChatModel model = model(stub.baseUrl(), Duration.ofSeconds(3), 0);

			Integer firstText = model.stream(prompt())
				.map(SpringAiObservedBehaviorTests::text)
				.filter(value -> !value.isEmpty())
				.map(String::length)
				.next()
				.block(Duration.ofSeconds(5));

			assertThat(firstText).isEqualTo(1);
			assertThat(stub.awaitRequest()).isTrue();
			assertThat(stub.awaitClientClosed()).isTrue();
		}
	}

	@Test
	void recordsWhetherA64KiBFrameIsAcceptedByTheDefaultReadBound() throws Exception {
		String oversized = "X".repeat(64 * 1024);
		try (var stub = DeterministicOpenAiStub.start((exchange, request) -> DeterministicOpenAiStub.sse(exchange,
				List.of(DeterministicOpenAiStub.roleChunk(), DeterministicOpenAiStub.textChunk(oversized),
						DeterministicOpenAiStub.stopChunk(), "[DONE]")))) {
			OpenAiChatModel model = model(stub, Duration.ofSeconds(5), 0);

			String text = model.stream(prompt())
				.map(SpringAiObservedBehaviorTests::text)
				.collectList()
				.block(Duration.ofSeconds(8))
				.stream()
				.reduce("", String::concat);

			assertThat(text).hasSize(64 * 1024);
		}
	}

	private static OpenAiChatModel model(DeterministicOpenAiStub stub, Duration timeout, int retries) {
		return model(stub.baseUrl(), timeout, retries);
	}

	private static OpenAiChatModel model(String baseUrl, Duration timeout, int retries) {
		return OpenAiChatModel.builder()
			.options(OpenAiChatOptions.builder()
				.baseUrl(baseUrl)
				.apiKey("test-only")
				.model("stub-model")
				.timeout(timeout)
				.maxRetries(retries)
				.streamUsage(true)
				.build())
			.build();
	}

	private static Prompt prompt() {
		return new Prompt(List.of(new SystemMessage("Synthetic system prompt."),
				new UserMessage("Synthetic question.")));
	}

	private static String text(ChatResponse response) {
		if (response == null || response.getResult() == null) {
			return "";
		}
		return response.getResult().getOutput().getText();
	}
}
