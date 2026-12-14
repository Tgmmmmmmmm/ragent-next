package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class AdvancedRagEmbeddingGuardTests {

	private static final String MODEL = "qwen3-embedding:0.6b";
	private static final String DIGEST =
			"ac6da0dfba84a81fdbfbaf330198c33cd77c4cdfc53e8bc50eb581914a15621d";
	private static final ObjectMapper MAPPER = new ObjectMapper();

	@Test
	void budgetCountsBatchesBeforeSendAndRejectsTheNextRequestWithoutRetry() throws Exception {
		try (FakeOllamaServer target = new FakeOllamaServer(false);
				AdvancedRagHttpBudgetProxy proxy = new AdvancedRagHttpBudgetProxy(
						target.baseUri(), 3, 1)) {
			KnowledgeEmbeddingProperties properties = properties(proxy, Duration.ofSeconds(2));
			OllamaKnowledgeEmbeddingClient client = new OllamaKnowledgeEmbeddingClient(
					properties, MAPPER);

			assertThat(client.embed(List.of("a", "b", "c", "d", "e")).vectors()).hasSize(5);
			assertThat(client.embed(List.of("f")).vectors()).hasSize(1);
			assertThat(proxy.snapshot().embedAttempts()).isEqualTo(3);
			assertThat(proxy.snapshot().embedForwarded()).isEqualTo(3);
			assertThat(proxy.snapshot().tagsAttempts()).isEqualTo(1);
			assertThat(proxy.snapshot().tagsSucceeded()).isEqualTo(1);
			assertThat(proxy.snapshot().firstEmbedAfterVerifiedTags()).isTrue();
			assertThat(proxy.snapshot().observedModelName()).isEqualTo(MODEL);
			assertThat(proxy.snapshot().observedModelDigest()).isEqualTo(DIGEST);
			assertThat(target.embedRequests()).isEqualTo(3);

			assertThatThrownBy(() -> client.embed(List.of("g")))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("status 429");
			assertThat(proxy.snapshot().embedAttempts()).isEqualTo(4);
			assertThat(proxy.snapshot().embedForwarded()).isEqualTo(3);
			assertThat(proxy.snapshot().embedRejected()).isEqualTo(1);
			assertThat(target.embedRequests()).isEqualTo(3);
		}
	}

	@Test
	void timedOutAttemptIsCountedAndThereIsNoImplicitRetry() throws Exception {
		try (FakeOllamaServer target = new FakeOllamaServer(true);
				AdvancedRagHttpBudgetProxy proxy = new AdvancedRagHttpBudgetProxy(
						target.baseUri(), 2, 1)) {
			KnowledgeEmbeddingProperties properties = properties(proxy, Duration.ofMillis(100));
			OllamaKnowledgeEmbeddingClient client = new OllamaKnowledgeEmbeddingClient(
					properties, MAPPER);

			assertThatThrownBy(() -> client.embed(List.of("slow")))
				.isInstanceOf(OllamaInferenceUncertainException.class);
			assertThat(target.requestStarted.await(2, TimeUnit.SECONDS)).isTrue();
			assertThat(proxy.snapshot().embedAttempts()).isEqualTo(1);
			assertThat(proxy.snapshot().embedForwarded()).isEqualTo(1);
			assertThat(target.embedRequests()).isEqualTo(1);
			target.release.countDown();
		}
	}

	@Test
	void embedBeforeIdentityVerificationIsRejectedBeforeForwarding() throws Exception {
		try (FakeOllamaServer target = new FakeOllamaServer(false);
				AdvancedRagHttpBudgetProxy proxy = new AdvancedRagHttpBudgetProxy(
						target.baseUri(), 1, 1)) {
			HttpClient client = HttpClient.newHttpClient();
			HttpRequest embed = HttpRequest.newBuilder(
					proxy.baseUrl().resolve("/api/embed"))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(
						"{\"model\":\"" + MODEL + "\",\"input\":[\"x\"],\"truncate\":false}"))
				.build();
			HttpResponse<String> response = client.send(embed,
					HttpResponse.BodyHandlers.ofString());
			assertThat(response.statusCode()).isEqualTo(503);
			assertThat(proxy.snapshot().embedAttempts()).isEqualTo(1);
			assertThat(proxy.snapshot().embedForwarded()).isZero();
			assertThat(proxy.snapshot().embedBeforeVerifiedTags()).isTrue();
			assertThat(target.embedRequests()).isZero();
		}
	}

	@Test
	void studyClientReusesSingleQueryEmbeddingAndBypassesCacheForProbes() {
		StubEmbedding delegate = new StubEmbedding();
		AdvancedRagStudyEmbeddingClient client = new AdvancedRagStudyEmbeddingClient(delegate);
		client.registerQueries(List.of("q1", "q2"));

		assertThat(client.embed(List.of("q1")).vectors()).hasSize(1);
		assertThat(client.embed(List.of("q1")).vectors()).hasSize(1);
		assertThat(delegate.calls.get()).isEqualTo(1);
		assertThat(client.snapshot().queryPhysicalEmbeds()).isEqualTo(1);
		assertThat(client.snapshot().queryCacheHits()).isEqualTo(1);

		client.probeDirect("q1", Instant.now().plusSeconds(30));
		assertThat(delegate.calls.get()).isEqualTo(2);
		assertThat(client.snapshot().directProbes()).isEqualTo(1);

		client.embed(List.of("synthetic document chunk"));
		assertThat(delegate.calls.get()).isEqualTo(3);
		assertThat(client.snapshot().queryPhysicalEmbeds()).isEqualTo(1);
	}

	private static KnowledgeEmbeddingProperties properties(
			AdvancedRagHttpBudgetProxy proxy, Duration timeout) {
		return new KnowledgeEmbeddingProperties("ollama", proxy.baseUrl().toString(), MODEL,
				DIGEST, 1024, timeout, 4);
	}

	private static final class StubEmbedding implements KnowledgeEmbeddingClient {

		private final AtomicInteger calls = new AtomicInteger();
		private final Identity identity = new Identity("ollama", MODEL, DIGEST, 1024,
				"exact-unicode-text-no-truncate-v1");

		@Override
		public EmbeddingResult embed(List<String> inputs) {
			calls.incrementAndGet();
			List<float[]> vectors = new ArrayList<>();
			for (String ignored : inputs) {
				float[] vector = new float[1024];
				vector[0] = 1;
				vectors.add(vector);
			}
			return new EmbeddingResult(List.copyOf(vectors), identity);
		}

		@Override
		public Identity identity() {
			return identity;
		}
	}

	private static final class FakeOllamaServer implements AutoCloseable {

		private final HttpServer server;
		private final AtomicInteger embeddings = new AtomicInteger();
		private final boolean blockEmbed;
		private final CountDownLatch requestStarted = new CountDownLatch(1);
		private final CountDownLatch release = new CountDownLatch(1);

		private FakeOllamaServer(boolean blockEmbed) throws IOException {
			this.blockEmbed = blockEmbed;
			this.server = HttpServer.create(new InetSocketAddress(
					InetAddress.getLoopbackAddress(), 0), 0);
			server.createContext("/api/tags", exchange -> write(exchange, 200,
					tagsJson()));
			server.createContext("/api/embed", this::embed);
			server.start();
		}

		private URI baseUri() {
			return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
		}

		private int embedRequests() {
			return embeddings.get();
		}

		private void embed(HttpExchange exchange) throws IOException {
			embeddings.incrementAndGet();
			byte[] body = exchange.getRequestBody().readAllBytes();
			if (blockEmbed) {
				requestStarted.countDown();
				try {
					release.await(5, TimeUnit.SECONDS);
				}
				catch (InterruptedException exception) {
					Thread.currentThread().interrupt();
				}
			}
			int count = MAPPER.readTree(body).path("input").size();
			write(exchange, 200, embeddingsJson(count));
		}

		@Override
		public void close() {
			release.countDown();
			server.stop(0);
		}

		private static String tagsJson() {
			return "{\"models\":[{\"name\":\"" + MODEL + "\",\"model\":\"" + MODEL
					+ "\",\"digest\":\"sha256:" + DIGEST + "\"}]}";
		}

		private static String embeddingsJson(int count) {
			StringBuilder json = new StringBuilder("{\"model\":\"").append(MODEL)
				.append("\",\"embeddings\":[");
			for (int row = 0; row < count; row++) {
				if (row > 0) {
					json.append(',');
				}
				json.append('[').append("1.0");
				for (int index = 1; index < 1024; index++) {
					json.append(",0.0");
				}
				json.append(']');
			}
			return json.append("]}").toString();
		}

		private static void write(HttpExchange exchange, int status, String body)
				throws IOException {
			byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(status, bytes.length);
			try (var output = exchange.getResponseBody()) {
				output.write(bytes);
			}
		}
	}
}
