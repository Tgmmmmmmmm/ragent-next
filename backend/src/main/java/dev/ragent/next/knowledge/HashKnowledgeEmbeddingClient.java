package dev.ragent.next.knowledge;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

final class HashKnowledgeEmbeddingClient implements KnowledgeEmbeddingClient {

	private final int dimension;
	private final Identity identity;

	HashKnowledgeEmbeddingClient(int dimension) {
		this.dimension = dimension;
		this.identity = new Identity("local", "synthetic-hash-embedding",
				"synthetic-v1", dimension, "unicode-codepoint-bigram-v1");
	}

	@Override
	public EmbeddingResult embed(List<String> inputs) {
		List<float[]> vectors = new ArrayList<>(inputs.size());
		for (String input : inputs) {
			vectors.add(embedOne(input));
		}
		return new EmbeddingResult(List.copyOf(vectors), identity);
	}

	@Override
	public Identity identity() {
		return identity;
	}

	private float[] embedOne(String input) {
		float[] vector = new float[dimension];
		String normalized = input.toLowerCase(java.util.Locale.ROOT);
		int previous = -1;
		for (int index = 0; index < normalized.length(); ) {
			int codePoint = normalized.codePointAt(index);
			if (Character.isLetterOrDigit(codePoint)) {
				add(vector, Integer.toString(codePoint));
				if (previous >= 0) {
					add(vector, previous + ":" + codePoint);
				}
				previous = codePoint;
			}
			else {
				previous = -1;
			}
			index += Character.charCount(codePoint);
		}
		if (previous < 0 && normalized.codePoints().noneMatch(Character::isLetterOrDigit)) {
			add(vector, normalized);
		}
		normalize(vector, input);
		return vector;
	}

	private void add(float[] vector, String token) {
		byte[] digest = sha256(token);
		int index = Math.floorMod(
				((digest[0] & 0xff) << 24) | ((digest[1] & 0xff) << 16)
						| ((digest[2] & 0xff) << 8) | (digest[3] & 0xff),
				dimension);
		float sign = (digest[4] & 1) == 0 ? 1.0f : -1.0f;
		vector[index] += sign;
	}

	private static void normalize(float[] vector, String input) {
		double sum = 0;
		for (float value : vector) {
			sum += value * value;
		}
		if (sum == 0) {
			vector[Math.floorMod(input.hashCode(), vector.length)] = 1.0f;
			sum = 1.0;
		}
		float norm = (float) Math.sqrt(sum);
		for (int index = 0; index < vector.length; index++) {
			vector[index] /= norm;
		}
	}

	private static byte[] sha256(String value) {
		try {
			return MessageDigest.getInstance("SHA-256")
				.digest(value.getBytes(StandardCharsets.UTF_8));
		}
		catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException("SHA-256 is unavailable", exception);
		}
	}
}
