package dev.ragent.next.knowledge;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class AdvancedRagHttpBudgetProxy implements AutoCloseable {

	private static final int MAX_BODY_BYTES = 2 * 1024 * 1024;
	private static final ObjectMapper MAPPER = new ObjectMapper();

	private final URI target;
	private final int maxEmbedRequests;
	private final int maxTagsRequests;
	private final String expectedModel;
	private final HttpClient client;
	private final HttpServer server;
	private final ExecutorService executor;
	private final AtomicInteger embedAttempts = new AtomicInteger();
	private final AtomicInteger embedForwarded = new AtomicInteger();
	private final AtomicInteger embedRejected = new AtomicInteger();
	private final AtomicInteger tagsAttempts = new AtomicInteger();
	private final AtomicInteger tagsForwarded = new AtomicInteger();
	private final AtomicInteger tagsSucceeded = new AtomicInteger();
	private final AtomicInteger unexpectedRequests = new AtomicInteger();
	private volatile boolean embedBeforeVerifiedTags;
	private volatile boolean firstEmbedAfterVerifiedTags;
	private volatile String observedModelName;
	private volatile String observedModelDigest;

	AdvancedRagHttpBudgetProxy(URI target, int maxEmbedRequests, int maxTagsRequests) {
		this(target, maxEmbedRequests, maxTagsRequests, null);
	}

	AdvancedRagHttpBudgetProxy(URI target, int maxEmbedRequests, int maxTagsRequests,
			String expectedModel) {
		this.target = target;
		this.maxEmbedRequests = maxEmbedRequests;
		this.maxTagsRequests = maxTagsRequests;
		this.expectedModel = expectedModel;
		try {
			this.server = HttpServer.create(new InetSocketAddress(
					InetAddress.getLoopbackAddress(), 0), 0);
			this.executor = Executors.newFixedThreadPool(2, runnable -> {
				Thread thread = new Thread(runnable, "f18-http-budget-proxy");
				thread.setDaemon(true);
				return thread;
			});
			this.server.setExecutor(executor);
			this.server.createContext("/", this::handle);
			this.server.start();
		}
		catch (IOException exception) {
			throw new IllegalStateException("Unable to start F-18 HTTP budget proxy", exception);
		}
		this.client = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(5))
			.followRedirects(HttpClient.Redirect.NEVER)
			.build();
	}

	URI baseUrl() {
		return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
	}

	Snapshot snapshot() {
		return new Snapshot(embedAttempts.get(), embedForwarded.get(), embedRejected.get(),
				tagsAttempts.get(), tagsForwarded.get(), tagsSucceeded.get(),
				unexpectedRequests.get(), embedBeforeVerifiedTags,
				firstEmbedAfterVerifiedTags, observedModelName, observedModelDigest);
	}

	private void handle(HttpExchange exchange) throws IOException {
		String path = exchange.getRequestURI().getPath();
		if ("/api/tags".equals(path) && "GET".equals(exchange.getRequestMethod())) {
			handleTags(exchange);
			return;
		}
		if ("/api/embed".equals(path) && "POST".equals(exchange.getRequestMethod())) {
			handleEmbed(exchange);
			return;
		}
		unexpectedRequests.incrementAndGet();
		write(exchange, 404, "{\"error\":\"unexpected_f18_proxy_request\"}");
	}

	private void handleTags(HttpExchange exchange) throws IOException {
		tagsAttempts.incrementAndGet();
		if (tagsAttempts.get() > maxTagsRequests) {
			write(exchange, 429, "{\"error\":\"tags_budget_exceeded\"}");
			return;
		}
		tagsForwarded.incrementAndGet();
		ForwardResult result = forward("GET", "/api/tags", null, Duration.ofSeconds(30));
		if (result.status() == 200) {
			tagsSucceeded.incrementAndGet();
			captureObservedModel(result.body());
		}
		write(exchange, result.status(), result.body());
	}

	private void handleEmbed(HttpExchange exchange) throws IOException {
		int attempt = embedAttempts.incrementAndGet();
		if (tagsSucceeded.get() == 0) {
			embedBeforeVerifiedTags = true;
			embedRejected.incrementAndGet();
			write(exchange, 503, "{\"error\":\"model_identity_not_verified\"}");
			return;
		}
		if (attempt > maxEmbedRequests) {
			embedRejected.incrementAndGet();
			write(exchange, 429, "{\"error\":\"embed_budget_exceeded\"}");
			return;
		}
		byte[] requestBody = exchange.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
		if (requestBody.length > MAX_BODY_BYTES) {
			embedRejected.incrementAndGet();
			write(exchange, 413, "{\"error\":\"embed_request_too_large\"}");
			return;
		}
		firstEmbedAfterVerifiedTags = true;
		embedForwarded.incrementAndGet();
		ForwardResult result = forward("POST", "/api/embed", requestBody, Duration.ofSeconds(125));
		write(exchange, result.status(), result.body());
	}

	private ForwardResult forward(String method, String path, byte[] body, Duration timeout) {
		try {
			HttpRequest.Builder builder = HttpRequest.newBuilder(target.resolve(path))
				.timeout(timeout);
			if (body == null) {
				builder.GET();
			}
			else {
				builder.header("Content-Type", "application/json")
					.POST(HttpRequest.BodyPublishers.ofByteArray(body));
			}
			HttpResponse<byte[]> response = client.send(builder.build(),
					HttpResponse.BodyHandlers.ofByteArray());
			return new ForwardResult(response.statusCode(), response.body());
		}
		catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return new ForwardResult(502,
					"{\"error\":\"forward_interrupted\"}".getBytes(StandardCharsets.UTF_8));
		}
		catch (IOException exception) {
			return new ForwardResult(502,
					"{\"error\":\"forward_transport_failed\"}".getBytes(StandardCharsets.UTF_8));
		}
	}

	private void captureObservedModel(byte[] body) {
		try {
			JsonNode models = MAPPER.readTree(body).path("models");
			if (!models.isArray()) {
				return;
			}
			JsonNode fallback = null;
			for (JsonNode candidate : models) {
				String name = candidate.path("name").asText();
				String model = candidate.path("model").asText();
				if (expectedModel == null || expectedModel.equals(name)
						|| expectedModel.equals(model)) {
					observedModelName = model.isBlank() ? name : model;
					observedModelDigest = candidate.path("digest").asText()
						.replaceFirst("^sha256:", "");
					return;
				}
				if (fallback == null && !name.isBlank()) {
					fallback = candidate;
				}
			}
			if (fallback != null) {
				observedModelName = fallback.path("name").asText();
				observedModelDigest = fallback.path("digest").asText()
					.replaceFirst("^sha256:", "");
			}
		}
		catch (RuntimeException ignored) {
			// The production client validates the actual tags response independently.
		}
	}

	private static void write(HttpExchange exchange, int status, byte[] body)
			throws IOException {
		exchange.getResponseHeaders().set("Content-Type", "application/json");
		exchange.sendResponseHeaders(status, body.length);
		try (var output = exchange.getResponseBody()) {
			output.write(body);
		}
	}

	private static void write(HttpExchange exchange, int status, String body)
			throws IOException {
		write(exchange, status, body.getBytes(StandardCharsets.UTF_8));
	}

	@Override
	public void close() {
		server.stop(0);
		executor.shutdownNow();
		client.close();
	}

	record Snapshot(int embedAttempts, int embedForwarded, int embedRejected,
			int tagsAttempts, int tagsForwarded, int tagsSucceeded,
			int unexpectedRequests, boolean embedBeforeVerifiedTags,
			boolean firstEmbedAfterVerifiedTags, String observedModelName,
			String observedModelDigest) {
	}

	private record ForwardResult(int status, byte[] body) {
	}
}
