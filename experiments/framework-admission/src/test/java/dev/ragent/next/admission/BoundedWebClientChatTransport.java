package dev.ragent.next.admission;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import io.netty.channel.ChannelOption;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.netty.http.client.HttpClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class BoundedWebClientChatTransport {

	static final int MAX_FRAME_BYTES = 32 * 1024;
	static final int MAX_CUMULATIVE_BYTES = 256 * 1024;
	static final int MAX_EVENTS = 1024;

	sealed interface ChatEvent permits TextEvent, TerminalEvent {
	}

	record TextEvent(String text) implements ChatEvent {
	}

	record Usage(boolean known, Integer inputTokens, Integer outputTokens) {
	}

	record TerminalEvent(Usage usage) implements ChatEvent {
	}

	static final class ProtocolException extends RuntimeException {

		ProtocolException(String message) {
			super(message);
		}
	}

	static final class HttpStatusException extends RuntimeException {

		private final int status;

		HttpStatusException(int status) {
			super("HTTP status " + status);
			this.status = status;
		}

		int status() {
			return status;
		}
	}

	private final WebClient webClient;
	private final ObjectMapper objectMapper;
	private final Duration responseTimeout;

	BoundedWebClientChatTransport(String baseUrl, Duration responseTimeout) {
		this.objectMapper = new ObjectMapper();
		this.responseTimeout = responseTimeout;
		HttpClient httpClient = HttpClient.create()
			.option(ChannelOption.CONNECT_TIMEOUT_MILLIS, Math.toIntExact(responseTimeout.toMillis()))
			.responseTimeout(responseTimeout)
			.followRedirect(false);
		this.webClient = WebClient.builder()
			.baseUrl(baseUrl)
			.clientConnector(new ReactorClientHttpConnector(httpClient))
			.build();
	}

	Flux<ChatEvent> stream(String model, String systemPrompt, String userMessage, Duration deadline) {
		return Flux.defer(() -> {
			ParserState parser = new ParserState();
			Map<String, Object> request = Map.of("model", model, "stream", true, "messages",
					List.of(Map.of("role", "system", "content", systemPrompt),
							Map.of("role", "user", "content", userMessage)));
			return webClient.post()
				.uri("/v1/chat/completions")
				.contentType(MediaType.APPLICATION_JSON)
				.accept(MediaType.TEXT_EVENT_STREAM)
				.bodyValue(request)
				.exchangeToFlux(response -> responseBody(response, parser))
				.timeout(deadline)
				.concatWith(Flux.defer(() -> parser.done
						? Flux.empty()
						: Flux.error(new ProtocolException("missing explicit [DONE]"))));
		});
	}

	private Flux<ChatEvent> responseBody(ClientResponse response, ParserState parser) {
		if (!response.statusCode().is2xxSuccessful()) {
			int status = response.statusCode().value();
			return response.releaseBody().thenMany(Flux.error(new HttpStatusException(status)));
		}
		return response.bodyToFlux(DataBuffer.class)
			.concatMapIterable(parser::feed);
	}

	private final class ParserState {

		private final ByteArrayOutputStream line = new ByteArrayOutputStream();
		private int cumulativeBytes;
		private int events;
		private int textBytes;
		private boolean stop;
		private boolean nonStopFinish;
		private Usage usage = new Usage(false, null, null);
		private boolean done;

		List<ChatEvent> feed(DataBuffer dataBuffer) {
			try {
				byte[] bytes = new byte[dataBuffer.readableByteCount()];
				dataBuffer.read(bytes);
				List<ChatEvent> emitted = new ArrayList<>();
				for (byte value : bytes) {
					cumulativeBytes++;
					if (cumulativeBytes > MAX_CUMULATIVE_BYTES) {
						throw new ProtocolException("cumulative response bytes exceeded");
					}
					line.write(value);
					if (line.size() > MAX_FRAME_BYTES) {
						throw new ProtocolException("SSE frame bytes exceeded");
					}
					if (value == '\n') {
						parseLine(emitted);
					}
				}
				return emitted;
			}
			finally {
				DataBufferUtils.release(dataBuffer);
			}
		}

		private void parseLine(List<ChatEvent> emitted) {
			byte[] raw = line.toByteArray();
			line.reset();
			int length = raw.length;
			if (length > 0 && raw[length - 1] == '\n') {
				length--;
			}
			if (length > 0 && raw[length - 1] == '\r') {
				length--;
			}
			String value = new String(raw, 0, length, StandardCharsets.UTF_8);
			if (value.isEmpty() || value.startsWith(":")) {
				return;
			}
			if (!value.startsWith("data:")) {
				return;
			}
			events++;
			if (events > MAX_EVENTS) {
				throw new ProtocolException("SSE event count exceeded");
			}
			String payload = value.substring(5);
			if (payload.startsWith(" ")) {
				payload = payload.substring(1);
			}
			if (done) {
				throw new ProtocolException("data received after [DONE]");
			}
			if ("[DONE]".equals(payload)) {
				if (!stop || nonStopFinish || textBytes == 0) {
					throw new ProtocolException("non-success completion");
				}
				done = true;
				emitted.add(new TerminalEvent(usage));
				return;
			}
			parseChunk(payload, emitted);
		}

		private void parseChunk(String payload, List<ChatEvent> emitted) {
			JsonNode root;
			try {
				root = objectMapper.readTree(payload);
			}
			catch (RuntimeException exception) {
				throw new ProtocolException("invalid JSON frame: " + payload.substring(0, Math.min(payload.length(), 160)));
			}
			JsonNode choices = root.path("choices");
			if (!choices.isArray() || choices.size() > 1) {
				throw new ProtocolException("invalid choices");
			}
			JsonNode usageNode = root.path("usage");
			if (usageNode.isObject()) {
				usage = new Usage(true, integerOrNull(usageNode.path("prompt_tokens")),
						integerOrNull(usageNode.path("completion_tokens")));
			}
			if (choices.isEmpty()) {
				return;
			}
			JsonNode choice = choices.get(0);
			JsonNode delta = choice.path("delta");
			if (delta.has("tool_calls")) {
				throw new ProtocolException("tool call is not a text success");
			}
			JsonNode content = delta.path("content");
			if (!content.isNull() && !content.isMissingNode()) {
				String text = content.asString();
				if (!text.isEmpty()) {
					textBytes += text.getBytes(StandardCharsets.UTF_8).length;
					emitted.add(new TextEvent(text));
				}
			}
			JsonNode finishReason = choice.path("finish_reason");
			if (!finishReason.isNull() && !finishReason.isMissingNode()) {
				if ("stop".equals(finishReason.asString())) {
					stop = true;
				}
				else {
					nonStopFinish = true;
				}
			}
		}

		private Integer integerOrNull(JsonNode node) {
			return node.isNumber() ? node.asInt() : null;
		}
	}
}
