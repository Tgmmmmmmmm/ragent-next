package dev.ragent.next.chat;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

final class DeterministicOpenAiStub implements AutoCloseable {

	@FunctionalInterface
	interface Scenario {

		void handle(HttpExchange exchange, int requestNumber) throws IOException, InterruptedException;
	}

	record CapturedRequest(String method, String path, String body, int bodyByteCount,
			String authorization, String connection) {
	}

	private final HttpServer server;
	private final ExecutorService executor;
	private final AtomicInteger requestCount = new AtomicInteger();
	private final List<CapturedRequest> requests = new CopyOnWriteArrayList<>();
	private final AtomicReference<Scenario> scenario;

	private DeterministicOpenAiStub(Scenario scenario) throws IOException {
		this.scenario = new AtomicReference<>(scenario);
		executor = Executors.newCachedThreadPool();
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/", exchange -> {
			int requestNumber = requestCount.incrementAndGet();
			byte[] rawBody = exchange.getRequestBody().readAllBytes();
			requests.add(new CapturedRequest(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
					new String(rawBody, StandardCharsets.UTF_8), rawBody.length,
					exchange.getRequestHeaders().getFirst("Authorization"),
					exchange.getRequestHeaders().getFirst("Connection")));
			try {
				this.scenario.get().handle(exchange, requestNumber);
			}
			catch (InterruptedException exception) {
				Thread.currentThread().interrupt();
				fail(exchange, 500, "interrupted");
			}
			catch (RuntimeException exception) {
				fail(exchange, 500, "stub_failure");
			}
			finally {
				exchange.close();
			}
		});
		server.setExecutor(executor);
		server.start();
	}

	static DeterministicOpenAiStub start(Scenario scenario) throws IOException {
		return new DeterministicOpenAiStub(scenario);
	}

	String baseUrl() {
		return "http://127.0.0.1:" + server.getAddress().getPort();
	}

	URI chatUri() {
		return URI.create(baseUrl() + "/chat/completions");
	}

	int requestCount() {
		return requestCount.get();
	}

	List<CapturedRequest> requests() {
		return List.copyOf(requests);
	}

	void reset(Scenario nextScenario) {
		requestCount.set(0);
		requests.clear();
		scenario.set(nextScenario);
	}

	static void sse(HttpExchange exchange, List<String> data) throws IOException {
		exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
		exchange.getResponseHeaders().set("Connection", "close");
		exchange.sendResponseHeaders(200, 0);
		try (OutputStream output = exchange.getResponseBody()) {
			output.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
			output.flush();
			for (String value : data) {
				writeData(output, value);
			}
		}
	}

	static void writeData(OutputStream output, String value) throws IOException {
		output.write(("data: " + value + "\n\n").getBytes(StandardCharsets.UTF_8));
		output.flush();
	}

	static void writeKeepAlive(OutputStream output) throws IOException {
		output.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
		output.flush();
	}

	static void fail(HttpExchange exchange, int status, String code) throws IOException {
		if (exchange.getResponseCode() != -1) {
			return;
		}
		byte[] body = ("{\"error\":{\"message\":\"" + code + "\",\"type\":\"invalid_request_error\","
				+ "\"code\":\"" + code + "\"}}").getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", "application/json");
		exchange.sendResponseHeaders(status, body.length);
		exchange.getResponseBody().write(body);
	}

	static String roleChunk() {
		return chunk("\"delta\":{\"role\":\"assistant\"},\"finish_reason\":null");
	}

	static String textChunk(String text) {
		return chunk("\"delta\":{\"content\":\"" + text + "\"},\"finish_reason\":null");
	}

	static String stopChunk() {
		return chunk("\"delta\":{},\"finish_reason\":\"stop\"");
	}

	static String lengthChunk() {
		return chunk("\"delta\":{},\"finish_reason\":\"length\"");
	}

	static String usageChunk() {
		return "{\"id\":\"chatcmpl-stub\",\"object\":\"chat.completion.chunk\",\"created\":1,"
				+ "\"model\":\"deepseek-flash\",\"choices\":[],"
				+ "\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":2,\"total_tokens\":13,"
				+ "\"prompt_cache_hit_tokens\":3,\"prompt_cache_miss_tokens\":8,"
				+ "\"prompt_tokens_details\":{\"cached_tokens\":3}}}";
	}

	static String stopChunkWithUsage() {
		return "{\"id\":\"chatcmpl-stub\",\"object\":\"chat.completion.chunk\",\"created\":1,"
				+ "\"model\":\"deepseek-flash\",\"choices\":[{\"index\":0,\"delta\":{},"
				+ "\"finish_reason\":\"stop\"}],"
				+ "\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":2,\"total_tokens\":13,"
				+ "\"prompt_cache_hit_tokens\":3,\"prompt_cache_miss_tokens\":8,"
				+ "\"prompt_tokens_details\":{\"cached_tokens\":3}}}";
	}

	private static String chunk(String choiceFields) {
		return "{\"id\":\"chatcmpl-stub\",\"object\":\"chat.completion.chunk\",\"created\":1,"
				+ "\"model\":\"deepseek-flash\",\"choices\":[{\"index\":0," + choiceFields + "}]}";
	}

	@Override
	public void close() {
		server.stop(0);
		executor.shutdownNow();
	}
}
