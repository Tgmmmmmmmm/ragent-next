package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class OllamaKnowledgeEmbeddingClientTests {

	private static final String MODEL = "qwen3-embedding:0.6b";
	private static final String DIGEST =
			"ac6da0dfba84a81fdbfbaf330198c33cd77c4cdfc53e8bc50eb581914a15621d";

	private HttpServer server;
	private final AtomicReference<String> requestBody = new AtomicReference<>();
	private final AtomicReference<String> tagsResponse = new AtomicReference<>();
	private volatile String responseBody;
	private volatile int responseStatus;
	private volatile long responseDelayMillis;

	@BeforeEach
	void startServer() throws Exception {
		responseStatus = 200;
		responseDelayMillis = 0;
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/api/embed", exchange -> {
			requestBody.set(new String(exchange.getRequestBody().readAllBytes(),
					StandardCharsets.UTF_8));
			if (responseDelayMillis > 0) {
				try {
					Thread.sleep(responseDelayMillis);
				}
				catch (InterruptedException exception) {
					Thread.currentThread().interrupt();
				}
			}
			byte[] body = responseBody.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(responseStatus, body.length);
			exchange.getResponseBody().write(body);
			exchange.close();
		});
		server.createContext("/api/tags", exchange -> {
			byte[] body = tagsResponse.get().getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, body.length);
			exchange.getResponseBody().write(body);
			exchange.close();
		});
		tagsResponse.set(tags(DIGEST));
		server.start();
	}

	@AfterEach
	void stopServer() {
		server.stop(0);
	}

	@Test
	void sendsFixedNativeEmbedRequestAndValidatesResponse() {
		responseStatus = 200;
		responseBody = response("qwen3-embedding:0.6b", 2);
		OllamaKnowledgeEmbeddingClient client = client();

		KnowledgeEmbeddingClient.EmbeddingResult result = client.embed(
				List.of("Synthetic refund", "合成退款"));

		assertThat(result.vectors()).hasSize(2);
		assertThat(result.identity().model()).isEqualTo("qwen3-embedding:0.6b");
		assertThat(requestBody.get()).contains("\"model\":\"qwen3-embedding:0.6b\"");
		assertThat(requestBody.get()).contains("\"truncate\":false");
	}

	@Test
	void rejectsWrongModelAndWrongEmbeddingCount() {
		OllamaKnowledgeEmbeddingClient client = client();

		responseStatus = 200;
		responseBody = response("other-model", 1);
		assertThatThrownBy(() -> client.embed(List.of("Synthetic")))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("model identity did not match");

		responseBody = response("qwen3-embedding:0.6b", 0);
		assertThatThrownBy(() -> client.embed(List.of("Synthetic")))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("embedding count did not match");
	}

	@Test
	void rejectsInvalidDimensionsValuesAndZeroVectors() {
		OllamaKnowledgeEmbeddingClient client = client();

		responseBody = embeddingResponse("[" + "1" + ",0".repeat(1022) + "]");
		assertThatThrownBy(() -> client.embed(List.of("Synthetic")))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("dimension did not match");

		String invalid = "[" + "1" + ",0".repeat(1022) + ",\"x\"]";
		responseBody = embeddingResponse(invalid);
		assertThatThrownBy(() -> client.embed(List.of("Synthetic")))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("invalid value");

		String zero = "[" + "0" + ",0".repeat(1023) + "]";
		responseBody = embeddingResponse(zero);
		assertThatThrownBy(() -> client.embed(List.of("Synthetic")))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("vector was zero");
	}

	@Test
	void rejectsAnOversizedResponse() {
		OllamaKnowledgeEmbeddingClient client = client();
		responseBody = "{\"padding\":\"" + "x".repeat(2 * 1024 * 1024) + "\"}";

		assertThatThrownBy(() -> client.embed(List.of("Synthetic")))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("response exceeded its limit");
	}

	@Test
	void rejectsAnElapsedIngestionDeadlineBeforeNetworkAccess() {
		OllamaKnowledgeEmbeddingClient client = client();

		assertThatThrownBy(() -> client.embed(List.of("Synthetic"),
				Instant.now().minusSeconds(1)))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("deadline was exceeded");
		assertThat(requestBody.get()).isNull();
	}

	@Test
	void rejectsAChangedRuntimeModelDigest() {
		tagsResponse.set(tags("0".repeat(64)));

		assertThatThrownBy(this::client)
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("runtime model digest did not match");
	}

	@Test
	void classifiesAnInFlightTimeoutAsUncertain() {
		responseDelayMillis = 1_500;
		responseBody = response("qwen3-embedding:0.6b", 1);
		OllamaKnowledgeEmbeddingClient client = client(Duration.ofMillis(500));

		assertThatThrownBy(() -> client.embed(List.of("Synthetic timeout")))
			.isInstanceOf(OllamaInferenceUncertainException.class)
			.hasMessageContaining("before exit was confirmed");
	}

	@Test
	void usesTheIngestionDeadlineBeyondTheQueryTimeout() {
		responseDelayMillis = 300;
		responseBody = response("qwen3-embedding:0.6b", 1);
		OllamaKnowledgeEmbeddingClient client = client(Duration.ofMillis(100));

		KnowledgeEmbeddingClient.EmbeddingResult result = client.embed(
				List.of("Synthetic delayed cold start"),
				Instant.now().plusSeconds(2));

		assertThat(result.vectors()).hasSize(1);
		assertThat(result.vectors().getFirst()).hasSize(1024);
	}

	private OllamaKnowledgeEmbeddingClient client() {
		return client(Duration.ofSeconds(5));
	}

	private OllamaKnowledgeEmbeddingClient client(Duration timeout) {
		KnowledgeEmbeddingProperties properties = new KnowledgeEmbeddingProperties(
				"ollama", "http://127.0.0.1:" + server.getAddress().getPort(),
				MODEL, DIGEST,
				1024, timeout, 4);
		return new OllamaKnowledgeEmbeddingClient(properties, new ObjectMapper());
	}

	private static String tags(String digest) {
		return "{\"models\":[{\"name\":\"" + MODEL + "\",\"model\":\"" + MODEL
				+ "\",\"digest\":\"" + digest + "\"}]}";
	}

	private static String response(String model, int count) {
		String vector = "[" + "1" + ",0".repeat(1023) + "]";
		StringBuilder embeddings = new StringBuilder("[");
		for (int index = 0; index < count; index++) {
			if (index > 0) {
				embeddings.append(',');
			}
			embeddings.append(vector);
		}
		embeddings.append(']');
		return "{\"model\":\"" + model + "\",\"embeddings\":" + embeddings + "}";
	}

	private static String embeddingResponse(String vector) {
		return "{\"model\":\"" + MODEL + "\",\"embeddings\":[" + vector + "]}";
	}
}
