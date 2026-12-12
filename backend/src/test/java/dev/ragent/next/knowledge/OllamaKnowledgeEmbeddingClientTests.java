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

	private HttpServer server;
	private final AtomicReference<String> requestBody = new AtomicReference<>();
	private volatile String responseBody;
	private volatile int responseStatus;

	@BeforeEach
	void startServer() throws Exception {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/api/embed", exchange -> {
			requestBody.set(new String(exchange.getRequestBody().readAllBytes(),
					StandardCharsets.UTF_8));
			byte[] body = responseBody.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(responseStatus, body.length);
			exchange.getResponseBody().write(body);
			exchange.close();
		});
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
	void rejectsAnElapsedIngestionDeadlineBeforeNetworkAccess() {
		OllamaKnowledgeEmbeddingClient client = client();

		assertThatThrownBy(() -> client.embed(List.of("Synthetic"),
				Instant.now().minusSeconds(1)))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("deadline was exceeded");
		assertThat(requestBody.get()).isNull();
	}

	private OllamaKnowledgeEmbeddingClient client() {
		KnowledgeEmbeddingProperties properties = new KnowledgeEmbeddingProperties(
				"ollama", "http://127.0.0.1:" + server.getAddress().getPort(),
				"qwen3-embedding:0.6b", "ac6da0dfba84a81fdbfbaf330198c33cd77c4cdfc53e8bc50eb581914a15621d",
				1024, Duration.ofSeconds(5), 4);
		return new OllamaKnowledgeEmbeddingClient(properties, new ObjectMapper());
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
}
