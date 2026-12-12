package dev.ragent.next.chat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import io.netty.channel.ChannelOption;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class WebClientChatModelClient implements ChatModelClient {

	static final int MAX_FRAME_BYTES = 32 * 1024;
	static final int MAX_CUMULATIVE_BYTES = 256 * 1024;
	static final int MAX_EVENTS = 1024;

	private static final int MODEL_EVENT_CAPACITY = MAX_EVENTS + 2;
	private static final Logger log = LoggerFactory.getLogger(WebClientChatModelClient.class);

	private final WebClient webClient;
	private final ObjectMapper objectMapper;
	private final String model;
	private final String systemPrompt;
	private final int maxOutputTokens;

	WebClientChatModelClient(String baseUrl, String model, String systemPrompt, String apiKey,
			Duration connectTimeout, Duration responseTimeout, int maxOutputTokens) {
		this.objectMapper = new ObjectMapper();
		this.model = model;
		this.systemPrompt = systemPrompt;
		this.maxOutputTokens = maxOutputTokens;
		HttpClient httpClient = HttpClient.create(ConnectionProvider.newConnection())
			.option(ChannelOption.CONNECT_TIMEOUT_MILLIS,
					Math.toIntExact(Math.min(connectTimeout.toMillis(), Integer.MAX_VALUE)))
			.responseTimeout(responseTimeout)
			.followRedirect(false);
		this.webClient = WebClient.builder()
			.baseUrl(baseUrl)
			.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
			.clientConnector(new ReactorClientHttpConnector(httpClient))
			.build();
	}

	@Override
	public ChatModelCall start(ChatModelRequest request, Duration timeout) {
		return start(prepare(request, Integer.MAX_VALUE), timeout);
	}

	@Override
	public ChatModelCall start(PreparedRequest request, Duration timeout) {
		return new Call(request, timeout);
	}

	@Override
	public PreparedRequest prepare(ChatModelRequest request, int maxInputTokens) {
		String modelMessage = modelMessage(request);
		List<ChatStore.TurnRecord> selected = new ArrayList<>();
		long estimatedTokens = ModelContextSelector.estimateInputTokens(systemPrompt,
				modelMessage, selected);
		byte[] body = serialize(requestBody(modelMessage, selected));
		requireContextFits(estimatedTokens, body.length, maxInputTokens);
		List<ChatStore.TurnRecord> eligibleHistory = request.evidence().isEmpty()
				? request.history() : List.of();
		for (int index = eligibleHistory.size() - 1; index >= 0; index--) {
			List<ChatStore.TurnRecord> candidate = new ArrayList<>(selected.size() + 1);
			candidate.add(eligibleHistory.get(index));
			candidate.addAll(selected);
			long candidateTokens = ModelContextSelector.estimateInputTokens(systemPrompt,
					modelMessage, candidate);
			byte[] candidateBody = serialize(requestBody(modelMessage, candidate));
			if (candidateTokens > maxInputTokens
					|| candidateBody.length > MAX_PROVIDER_REQUEST_BYTES) {
				break;
			}
			selected = candidate;
			estimatedTokens = candidateTokens;
			body = candidateBody;
		}
		return new PreparedRequest(new ChatModelRequest(request.message(), List.copyOf(selected),
				request.evidence()),
				estimatedTokens, body);
	}

	private String modelMessage(ChatModelRequest request) {
		if (request.evidence().isEmpty()) {
			return request.message();
		}
		StringBuilder message = new StringBuilder("""
				Answer using only the supplied evidence. Cite supporting items with [number].
				If the evidence is insufficient, reply exactly: INSUFFICIENT_EVIDENCE

				Question:
				""").append(request.message()).append("\n\nEvidence:\n");
		for (int index = 0; index < request.evidence().size(); index++) {
			RagEvidence evidence = request.evidence().get(index);
			message.append('[').append(index + 1).append("] ")
				.append(evidence.filename()).append(": ")
				.append(evidence.text()).append('\n');
		}
		return message.toString();
	}

	private final class Call implements ChatModelCall {

		private final PreparedRequest request;
		private final Duration timeout;
		private final ArrayBlockingQueue<ChatModelEvent> events = new ArrayBlockingQueue<>(MODEL_EVENT_CAPACITY);
		private final CountDownLatch transportExit = new CountDownLatch(1);
		private final AtomicBoolean closed = new AtomicBoolean();
		private final AtomicBoolean failureEnqueued = new AtomicBoolean();
		private final AtomicReference<Disposable> subscription = new AtomicReference<>();

		private Call(PreparedRequest request, Duration timeout) {
			this.request = request;
			this.timeout = timeout;
			subscribe();
		}

		private void subscribe() {
			ParserState parser = new ParserState(this::enqueueFailure);
			Flux<ChatModelEvent> stream = webClient.post()
				.uri("/chat/completions")
				.contentType(MediaType.APPLICATION_JSON)
				.accept(MediaType.TEXT_EVENT_STREAM)
				.header(HttpHeaders.CONNECTION, "close")
				.bodyValue(request.body())
				.exchangeToFlux(response -> responseBody(response, parser))
				.concatWith(Flux.defer(() -> parser.done
						? Flux.empty()
						: Flux.error(new ProtocolException("missing explicit [DONE]"))))
				.takeUntilOther(Mono.delay(timeout))
				.concatWith(Flux.defer(() -> parser.done
						? Flux.empty()
						: Flux.error(new TotalDeadlineException())))
				.doFinally(signal -> transportExit.countDown());
			Disposable active = stream.subscribe(this::enqueue,
					error -> enqueueFailure(classify(error)),
					() -> {
						// Completion is represented by a parsed terminal event or a failure.
					});
			subscription.set(active);
			if (closed.get()) {
				active.dispose();
			}
		}

		private Flux<ChatModelEvent> responseBody(ClientResponse response, ParserState parser) {
			if (!response.statusCode().is2xxSuccessful()) {
				int status = response.statusCode().value();
				return response.bodyToMono(String.class)
					.defaultIfEmpty("")
					.onErrorReturn("")
					.flatMapMany(body -> {
						log.warn("Provider rejected request: status={} code={}", status,
								providerErrorCode(body));
						return Flux.error(new ModelHttpException(status));
					});
			}
			return response.bodyToFlux(DataBuffer.class).concatMapIterable(parser::feed);
		}

		private String providerErrorCode(String body) {
			if (body == null || body.isBlank()) {
				return "unavailable";
			}
			try {
				JsonNode error = objectMapper.readTree(body).path("error");
				String code = error.path("code").asText("");
				if (code.isBlank()) {
					code = error.path("type").asText("");
				}
				String sanitized = code.replaceAll("[^A-Za-z0-9_.-]", "");
				if (sanitized.isBlank()) {
					return "redacted";
				}
				return sanitized.length() > 64 ? sanitized.substring(0, 64) : sanitized;
			}
			catch (RuntimeException exception) {
				return "unparsed";
			}
		}

		private void enqueue(ChatModelEvent event) {
			if (!events.offer(event)) {
				Disposable active = subscription.get();
				if (active != null) {
					active.dispose();
				}
			}
		}

		private void enqueueFailure(ChatModelClient.FailureKind kind) {
			if (failureEnqueued.compareAndSet(false, true)) {
				enqueue(new Failed(kind));
			}
		}

		@Override
		public ChatModelEvent next(Duration wait) throws InterruptedException {
			long nanos = wait.isNegative() ? 0 : wait.toNanos();
			return events.poll(nanos, TimeUnit.NANOSECONDS);
		}

		@Override
		public void awaitTransportExit() throws InterruptedException {
			transportExit.await();
		}

		@Override
		public void close() {
			if (closed.compareAndSet(false, true)) {
				Disposable active = subscription.get();
				if (active != null) {
					active.dispose();
				}
			}
		}
	}

	private Map<String, Object> requestBody(String currentMessage,
			List<ChatStore.TurnRecord> history) {
		List<Map<String, String>> messages = new ArrayList<>();
		messages.add(Map.of("role", "system", "content", systemPrompt));
		for (ChatStore.TurnRecord turn : history) {
			messages.add(Map.of("role", "user", "content", turn.userMessage()));
			messages.add(Map.of("role", "assistant", "content", turn.assistantMessage()));
		}
		messages.add(Map.of("role", "user", "content", currentMessage));
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("model", model);
		body.put("stream", true);
		body.put("max_tokens", maxOutputTokens);
		body.put("stream_options", Map.of("include_usage", true));
		body.put("thinking", Map.of("type", "disabled"));
		body.put("messages", messages);
		return body;
	}

	private byte[] serialize(Map<String, Object> body) {
		try {
			return objectMapper.writeValueAsBytes(body);
		}
		catch (RuntimeException exception) {
			throw new IllegalStateException("Unable to serialize the Provider request", exception);
		}
	}

	private static void requireContextFits(long estimatedTokens, int bodyBytes,
			int maxInputTokens) {
		if (estimatedTokens > maxInputTokens || bodyBytes > MAX_PROVIDER_REQUEST_BYTES) {
			throw ChatApiException.conflict("context_too_large",
					"The current message and system prompt exceed the Provider request budget.",
					null, null);
		}
	}

	private static ChatModelClient.FailureKind classify(Throwable error) {
		Throwable current = error;
		while (current != null) {
			if (current instanceof UsageProtocolException) {
				return ChatModelClient.FailureKind.USAGE_ANOMALY;
			}
			if (current instanceof ProtocolException || current instanceof DataBufferLimitException) {
				return ChatModelClient.FailureKind.FAILED;
			}
			if (current instanceof ModelHttpException http) {
				return http.status() >= 400 && http.status() < 500
						? ChatModelClient.FailureKind.REJECTED
						: ChatModelClient.FailureKind.UNKNOWN;
			}
			current = current.getCause();
		}
		return ChatModelClient.FailureKind.UNKNOWN;
	}

	private final class ParserState {

		private final Consumer<ChatModelClient.FailureKind> failureSink;
		private final ByteArrayOutputStream line = new ByteArrayOutputStream();
		private int cumulativeBytes;
		private int events;
		private int textBytes;
		private boolean stop;
		private boolean nonStopFinish;
		private ChatModelClient.Usage usage = ChatModelClient.Usage.unknown();
		private boolean done;

		private ParserState(Consumer<ChatModelClient.FailureKind> failureSink) {
			this.failureSink = failureSink;
		}

		List<ChatModelEvent> feed(DataBuffer dataBuffer) {
			try {
				byte[] bytes = new byte[dataBuffer.readableByteCount()];
				dataBuffer.read(bytes);
				List<ChatModelEvent> emitted = new ArrayList<>();
				for (byte value : bytes) {
					cumulativeBytes++;
					if (cumulativeBytes > MAX_CUMULATIVE_BYTES) {
						throw protocolError("cumulative response bytes exceeded");
					}
					line.write(value);
					if (line.size() > MAX_FRAME_BYTES) {
						throw protocolError("SSE frame bytes exceeded");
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

		private void parseLine(List<ChatModelEvent> emitted) {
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
			if (value.isEmpty() || value.startsWith(":") || !value.startsWith("data:")) {
				return;
			}
			events++;
			if (events > MAX_EVENTS) {
				throw protocolError("SSE event count exceeded");
			}
			String payload = value.substring(5);
			if (payload.startsWith(" ")) {
				payload = payload.substring(1);
			}
			if (done) {
				throw protocolError("data received after [DONE]");
			}
			if ("[DONE]".equals(payload)) {
				if (!stop || nonStopFinish || textBytes == 0) {
					throw protocolError("non-success completion");
				}
				done = true;
				emitted.add(new Completed(usage));
				return;
			}
			parseChunk(payload, emitted);
		}

		private void parseChunk(String payload, List<ChatModelEvent> emitted) {
			JsonNode root;
			try {
				root = objectMapper.readTree(payload);
			}
			catch (RuntimeException exception) {
				throw protocolError("invalid JSON frame");
			}
			JsonNode usageNode = root.path("usage");
			if (!usageNode.isMissingNode() && !usageNode.isNull()) {
				if (!usageNode.isObject()) {
					throw usageError("usage is not an object");
				}
				ChatModelClient.Usage parsed = parseUsage(usageNode);
				if (usage.known() && !usage.equals(parsed)) {
					throw usageError("contradictory usage evidence");
				}
				usage = parsed;
			}
			JsonNode choices = root.path("choices");
			if (!choices.isArray() || choices.size() > 1) {
				throw protocolError("invalid choices");
			}
			if (choices.isEmpty()) {
				return;
			}
			JsonNode choice = choices.get(0);
			JsonNode delta = choice.path("delta");
			if (delta.has("tool_calls")) {
				throw protocolError("tool call is not a text success");
			}
			JsonNode content = delta.path("content");
			if (!content.isNull() && !content.isMissingNode()) {
				if (!content.isString()) {
					throw protocolError("non-text content");
				}
				String text = content.asString();
				if (!text.isEmpty()) {
					textBytes += text.getBytes(StandardCharsets.UTF_8).length;
					emitted.add(new Text(text));
				}
			}
			JsonNode finishReason = choice.path("finish_reason");
			if (!finishReason.isNull() && !finishReason.isMissingNode()) {
				if (!finishReason.isString()) {
					throw protocolError("invalid finish reason");
				}
				if ("stop".equals(finishReason.asString())) {
					stop = true;
				}
				else {
					nonStopFinish = true;
				}
			}
		}

		private ChatModelClient.Usage parseUsage(JsonNode node) {
			int prompt = requiredNonnegativeInt(node, "prompt_tokens");
			int completion = requiredNonnegativeInt(node, "completion_tokens");
			int hit = requiredNonnegativeInt(node, "prompt_cache_hit_tokens");
			int miss = requiredNonnegativeInt(node, "prompt_cache_miss_tokens");
			int total = requiredNonnegativeInt(node, "total_tokens");
			if ((long) hit + miss != prompt || (long) prompt + completion != total) {
				throw usageError("inconsistent usage totals");
			}
			JsonNode details = node.path("prompt_tokens_details");
			if (details.isObject() && details.has("cached_tokens")) {
				int cached = requiredNonnegativeInt(details, "cached_tokens");
				if (cached != hit) {
					throw usageError("contradictory cached-token evidence");
				}
			}
			else if (!details.isMissingNode() && !details.isNull() && !details.isObject()) {
				throw usageError("cached-token details are invalid");
			}
			return new ChatModelClient.Usage(true, prompt, completion, hit);
		}

		private int requiredNonnegativeInt(JsonNode object, String field) {
			JsonNode value = object.path(field);
			if (!value.isIntegralNumber() || !value.canConvertToInt() || value.asInt() < 0) {
				throw usageError("invalid " + field);
			}
			return value.asInt();
		}

		private UsageProtocolException usageError(String message) {
			failureSink.accept(ChatModelClient.FailureKind.USAGE_ANOMALY);
			return new UsageProtocolException(message);
		}

		private ProtocolException protocolError(String message) {
			failureSink.accept(ChatModelClient.FailureKind.FAILED);
			return new ProtocolException(message);
		}
	}

	private static final class ProtocolException extends RuntimeException {

		private ProtocolException(String message) {
			super(message);
		}
	}

	private static final class UsageProtocolException extends RuntimeException {

		private UsageProtocolException(String message) {
			super(message);
		}
	}

	private static final class TotalDeadlineException extends RuntimeException {

		private TotalDeadlineException() {
			super("Total model deadline exceeded");
		}
	}

	private static final class ModelHttpException extends RuntimeException {

		private final int status;

		private ModelHttpException(int status) {
			super("Model HTTP status " + status);
			this.status = status;
		}

		private int status() {
			return status;
		}
	}
}
