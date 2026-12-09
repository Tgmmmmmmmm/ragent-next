package dev.ragent.next.admission;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import dev.ragent.next.admission.BoundedWebClientChatTransport.ChatEvent;
import dev.ragent.next.admission.BoundedWebClientChatTransport.ProtocolException;
import dev.ragent.next.admission.BoundedWebClientChatTransport.TerminalEvent;
import dev.ragent.next.admission.BoundedWebClientChatTransport.TextEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(20)
class WebClientCandidateTests {

	@Test
	void completesOnlyAfterStopAndExplicitDone() throws Exception {
		try (var stub = DeterministicOpenAiStub.start((exchange, request) -> DeterministicOpenAiStub.sse(exchange,
				List.of(DeterministicOpenAiStub.roleChunk(), DeterministicOpenAiStub.textChunk("A"),
						DeterministicOpenAiStub.textChunk("B"), DeterministicOpenAiStub.stopChunk(),
						DeterministicOpenAiStub.usageChunk(), "[DONE]")))) {
			List<ChatEvent> events = transport(stub).stream("stub-model", "Synthetic system prompt.",
					"Synthetic question.", Duration.ofSeconds(3))
				.collectList()
				.block(Duration.ofSeconds(5));

			assertThat(events).isNotNull();
			assertThat(text(events)).isEqualTo("AB");
			assertThat(events.getLast()).isInstanceOf(TerminalEvent.class);
			TerminalEvent terminal = (TerminalEvent) events.getLast();
			assertThat(terminal.usage())
				.isEqualTo(new BoundedWebClientChatTransport.Usage(true, 11, 2));
			assertThat(stub.requestCount()).isEqualTo(1);
			assertThat(stub.requests().getFirst().path()).isEqualTo("/v1/chat/completions");
			String requestBody = stub.requests().getFirst().body();
			assertThat(requestBody).contains("\"model\":\"stub-model\"");
			assertThat(requestBody.indexOf("\"role\":\"system\""))
				.isGreaterThanOrEqualTo(0)
				.isLessThan(requestBody.indexOf("\"role\":\"user\""));
		}
	}

	@Test
	void rejectsEofWithoutExplicitDone() throws Exception {
		try (var stub = DeterministicOpenAiStub.start((exchange, request) -> DeterministicOpenAiStub.sse(exchange,
				List.of(DeterministicOpenAiStub.roleChunk(), DeterministicOpenAiStub.textChunk("A"),
						DeterministicOpenAiStub.stopChunk())))) {
			assertThatThrownBy(() -> transport(stub).stream("stub-model", "system", "user", Duration.ofSeconds(5))
				.collectList()
				.block(Duration.ofSeconds(8))).isInstanceOf(ProtocolException.class)
				.hasMessage("missing explicit [DONE]");
			assertThat(stub.requestCount()).isEqualTo(1);
		}
	}

	@Test
	void rejects429WithoutRetry() throws Exception {
		try (var stub = DeterministicOpenAiStub.start((exchange, request) -> DeterministicOpenAiStub.fail(exchange,
				429, "rate_limit_exceeded"))) {
			assertThatThrownBy(() -> transport(stub).stream("stub-model", "system", "user", Duration.ofSeconds(3))
				.collectList()
				.block(Duration.ofSeconds(5))).isInstanceOf(BoundedWebClientChatTransport.HttpStatusException.class);
			assertThat(stub.requestCount()).isEqualTo(1);
		}
	}

	@Test
	void rejectsLengthFinishReasonEvenWithExplicitDone() throws Exception {
		try (var stub = DeterministicOpenAiStub.start((exchange, request) -> DeterministicOpenAiStub.sse(exchange,
				List.of(DeterministicOpenAiStub.roleChunk(), DeterministicOpenAiStub.textChunk("X"),
						DeterministicOpenAiStub.lengthChunk(), "[DONE]")))) {
			assertThatThrownBy(() -> transport(stub).stream("stub-model", "system", "user", Duration.ofSeconds(3))
				.collectList()
				.block(Duration.ofSeconds(5))).isInstanceOf(ProtocolException.class)
				.hasMessage("non-success completion");
			assertThat(stub.requestCount()).isEqualTo(1);
		}
	}

	@Test
	void rejectsRedirectWithoutFollowingIt() throws Exception {
		try (var stub = DeterministicOpenAiStub.start((exchange, request) -> {
			exchange.getResponseHeaders().set("Location", "/redirected");
			exchange.sendResponseHeaders(302, -1);
		})) {
			assertThatThrownBy(() -> transport(stub).stream("stub-model", "system", "user", Duration.ofSeconds(3))
				.collectList()
				.block(Duration.ofSeconds(5))).isInstanceOf(BoundedWebClientChatTransport.HttpStatusException.class);
			assertThat(stub.requestCount()).isEqualTo(1);
		}
	}

	@Test
	void cancellationClosesTheTransport() throws Exception {
		try (var stub = BlockingOpenAiServer.start(
				List.of(DeterministicOpenAiStub.roleChunk(), DeterministicOpenAiStub.textChunk("A")))) {
			TextEvent first = (TextEvent) transport(stub.baseUrl())
				.stream("stub-model", "system", "user", Duration.ofSeconds(3))
				.filter(TextEvent.class::isInstance)
				.next()
				.block(Duration.ofSeconds(5));

			assertThat(first.text()).isEqualTo("A");
			assertThat(stub.awaitRequest()).isTrue();
			assertThat(stub.awaitClientClosed()).isTrue();
		}
	}

	@Test
	void rejectsA64KiBFrameBeforeAccumulatingIt() throws Exception {
		try (var stub = BlockingOpenAiServer.start(List.of(DeterministicOpenAiStub.roleChunk(),
				DeterministicOpenAiStub.textChunk("X".repeat(64 * 1024))))) {
			assertThatThrownBy(() -> transport(stub.baseUrl())
				.stream("stub-model", "system", "user", Duration.ofSeconds(3))
				.collectList()
				.block(Duration.ofSeconds(5))).isInstanceOf(ProtocolException.class)
				.hasMessage("SSE frame bytes exceeded");
			assertThat(stub.awaitRequest()).isTrue();
			assertThat(stub.awaitClientClosed()).isTrue();
		}
	}

	@Test
	void rejectsCumulativeBytesBeyondLimit() throws Exception {
		List<String> events = new ArrayList<>();
		events.add(DeterministicOpenAiStub.roleChunk());
		for (int index = 0; index < 9; index++) {
			events.add(DeterministicOpenAiStub.textChunk("Y".repeat(30 * 1024)));
		}
		events.add(DeterministicOpenAiStub.stopChunk());
		events.add("[DONE]");
		try (var stub = DeterministicOpenAiStub.start((exchange, request) -> DeterministicOpenAiStub.sse(exchange,
				events))) {
			assertThatThrownBy(() -> transport(stub).stream("stub-model", "system", "user", Duration.ofSeconds(5))
				.collectList()
				.block(Duration.ofSeconds(8))).isInstanceOf(ProtocolException.class)
				.hasMessage("cumulative response bytes exceeded");
			assertThat(stub.requestCount()).isEqualTo(1);
		}
	}

	@Test
	void deadlineClosesTheTransportEvenWithKeepaliveFrames() throws Exception {
		try (var stub = BlockingOpenAiServer.start(List.of(DeterministicOpenAiStub.roleChunk()))) {
			assertThatThrownBy(() -> transport(stub.baseUrl()).stream("stub-model", "system", "user",
					Duration.ofMillis(500))
				.collectList()
				.block(Duration.ofSeconds(4))).isInstanceOf(RuntimeException.class);
			assertThat(stub.awaitRequest()).isTrue();
			assertThat(stub.awaitClientClosed()).isTrue();
		}
	}

	private static BoundedWebClientChatTransport transport(DeterministicOpenAiStub stub) {
		return transport(stub.baseUrl());
	}

	private static BoundedWebClientChatTransport transport(String baseUrl) {
		return new BoundedWebClientChatTransport(baseUrl, Duration.ofSeconds(3));
	}

	private static String text(List<ChatEvent> events) {
		return events.stream()
			.filter(TextEvent.class::isInstance)
			.map(TextEvent.class::cast)
			.map(TextEvent::text)
			.reduce("", String::concat);
	}
}
