package dev.ragent.next.knowledge;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class OllamaKnowledgeEmbeddingClient implements KnowledgeEmbeddingClient {

	private static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;

	private final URI baseUrl;
	private final URI endpoint;
	private final String model;
	private final int dimension;
	private final int batchSize;
	private final Duration timeout;
	private final Identity identity;
	private final HttpClient client;
	private final ObjectMapper objectMapper;

	OllamaKnowledgeEmbeddingClient(KnowledgeEmbeddingProperties properties,
			ObjectMapper objectMapper) {
		this.baseUrl = URI.create(properties.baseUrl().strip());
		this.endpoint = URI.create(baseUrl + "/api/embed");
		this.model = properties.model();
		this.dimension = properties.dimension();
		this.batchSize = properties.batchSize();
		this.timeout = properties.timeout();
		this.identity = new Identity("ollama", model, properties.modelDigest(), dimension,
				"exact-unicode-text-no-truncate-v1");
		this.objectMapper = objectMapper;
		this.client = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(2))
			.followRedirects(HttpClient.Redirect.NEVER)
			.build();
		verifyRuntimeIdentity();
	}

	@Override
	public EmbeddingResult embed(List<String> inputs) {
		return embed(inputs, null);
	}

	@Override
	public EmbeddingResult embed(List<String> inputs, Instant deadline) {
		List<float[]> vectors = new ArrayList<>(inputs.size());
		for (int start = 0; start < inputs.size(); start += batchSize) {
			Duration requestTimeout = requestTimeout(deadline);
			vectors.addAll(embedBatch(inputs.subList(start,
					Math.min(inputs.size(), start + batchSize)), requestTimeout));
		}
		return new EmbeddingResult(List.copyOf(vectors), identity);
	}

	private Duration requestTimeout(Instant deadline) {
		if (deadline == null) {
			return timeout;
		}
		Duration remaining = Duration.between(Instant.now(), deadline);
		if (remaining.isNegative() || remaining.isZero()) {
			throw new IllegalStateException("Ollama embedding deadline was exceeded");
		}
		return remaining.compareTo(timeout) < 0 ? remaining : timeout;
	}

	@Override
	public Identity identity() {
		return identity;
	}

	private List<float[]> embedBatch(List<String> inputs, Duration requestTimeout) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("model", model);
		body.put("input", inputs);
		body.put("truncate", false);
		try {
			byte[] requestBody = objectMapper.writeValueAsBytes(body);
			HttpRequest request = HttpRequest.newBuilder(endpoint)
				.timeout(requestTimeout)
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofByteArray(requestBody))
				.build();
			HttpResponse<InputStream> response = client.send(request,
					HttpResponse.BodyHandlers.ofInputStream());
			try (InputStream stream = response.body()) {
				if (response.statusCode() != 200) {
					throw new IllegalStateException(
							"Ollama embedding request was rejected with status " + response.statusCode());
				}
				byte[] responseBody = stream.readNBytes(MAX_RESPONSE_BYTES + 1);
				if (responseBody.length > MAX_RESPONSE_BYTES) {
					throw new IllegalStateException("Ollama embedding response exceeded its limit");
				}
				return parse(responseBody, inputs.size());
			}
		}
		catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			throw new OllamaInferenceUncertainException(
					"Ollama embedding request was interrupted before exit was confirmed", exception);
		}
		catch (IOException exception) {
			throw new OllamaInferenceUncertainException(
					"Ollama embedding transport ended before exit was confirmed", exception);
		}
		catch (RuntimeException exception) {
			if (exception instanceof IllegalStateException state) {
				throw state;
			}
			throw new IllegalStateException("Ollama embedding request failed", exception);
		}
	}

	private List<float[]> parse(byte[] payload, int expectedCount) {
		JsonNode root = objectMapper.readTree(payload);
			if (!model.equals(root.path("model").asText())) {
				throw new IllegalStateException("Ollama embedding model identity did not match");
			}
			JsonNode embeddingNodes = root.path("embeddings");
			if (!embeddingNodes.isArray() || embeddingNodes.size() != expectedCount) {
				throw new IllegalStateException("Ollama embedding count did not match the request");
			}
			List<float[]> vectors = new ArrayList<>(expectedCount);
			for (JsonNode embedding : embeddingNodes) {
				if (!embedding.isArray() || embedding.size() != dimension) {
					throw new IllegalStateException("Ollama embedding dimension did not match");
				}
				float[] vector = new float[dimension];
				double norm = 0;
				for (int index = 0; index < dimension; index++) {
					JsonNode value = embedding.get(index);
					if (!value.isNumber() || !Float.isFinite(value.floatValue())) {
						throw new IllegalStateException("Ollama embedding contained an invalid value");
					}
					vector[index] = value.floatValue();
					norm += vector[index] * vector[index];
				}
				if (norm < 1.0e-12) {
					throw new IllegalStateException("Ollama embedding vector was zero");
				}
				vectors.add(vector);
			}
		return vectors;
	}

	private void verifyRuntimeIdentity() {
		try {
			HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/api/tags"))
				.timeout(timeout)
				.GET()
				.build();
			HttpResponse<InputStream> response = client.send(request,
					HttpResponse.BodyHandlers.ofInputStream());
			try (InputStream stream = response.body()) {
				if (response.statusCode() != 200) {
					throw new IllegalStateException(
							"Ollama model inventory was rejected with status "
									+ response.statusCode());
				}
				byte[] responseBody = stream.readNBytes(MAX_RESPONSE_BYTES + 1);
				if (responseBody.length > MAX_RESPONSE_BYTES) {
					throw new IllegalStateException("Ollama model inventory exceeded its limit");
				}
				JsonNode models = objectMapper.readTree(responseBody).path("models");
				if (!models.isArray()) {
					throw new IllegalStateException("Ollama model inventory was invalid");
				}
				for (JsonNode candidate : models) {
					String name = candidate.path("name").asText();
					String modelField = candidate.path("model").asText();
					String digest = candidate.path("digest").asText();
					if ((model.equals(name) || model.equals(modelField))
							&& identity.digest().equals(digest.replaceFirst("^sha256:", ""))) {
						return;
					}
				}
				throw new IllegalStateException(
						"Ollama runtime model digest did not match configuration");
			}
		}
		catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Ollama model inventory was interrupted", exception);
		}
		catch (IOException | RuntimeException exception) {
			if (exception instanceof IllegalStateException state) {
				throw state;
			}
			throw new IllegalStateException("Ollama model inventory failed", exception);
		}
	}
}
