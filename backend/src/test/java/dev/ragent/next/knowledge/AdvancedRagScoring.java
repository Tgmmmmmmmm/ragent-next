package dev.ragent.next.knowledge;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class AdvancedRagScoring {

	private static final Comparator<ScoredChunk> ORDER =
			Comparator.comparingDouble(ScoredChunk::score)
				.reversed()
				.thenComparing(item -> item.chunk().id());

	private AdvancedRagScoring() {
	}

	record ChunkId(String documentId, int startOffset, int endOffset)
			implements Comparable<ChunkId> {

		ChunkId {
			if (documentId == null || documentId.isBlank()) {
				throw new IllegalArgumentException("documentId is required");
			}
			if (startOffset < 0 || endOffset <= startOffset) {
				throw new IllegalArgumentException("Invalid chunk code point range");
			}
		}

		@Override
		public int compareTo(ChunkId other) {
			int document = documentId.compareTo(other.documentId);
			if (document != 0) {
				return document;
			}
			int start = Integer.compare(startOffset, other.startOffset);
			return start != 0 ? start : Integer.compare(endOffset, other.endOffset);
		}
	}

	record ResearchChunk(ChunkId id, String text) {

		ResearchChunk {
			if (id == null || text == null || text.isEmpty()) {
				throw new IllegalArgumentException("Research chunk identity and text are required");
			}
		}
	}

	record ScoredChunk(ResearchChunk chunk, double score) {

		ScoredChunk {
			if (chunk == null) {
				throw new IllegalArgumentException("Scored chunk is required");
			}
			if (!Double.isFinite(score)) {
				throw new IllegalArgumentException("Scores must be finite");
			}
		}
	}

	static List<ScoredChunk> simpleLexical(List<ResearchChunk> corpus, String query, int limit) {
		requireLimit(limit);
		Set<String> queryTokens = new LinkedHashSet<>(
				AdvancedRagLexicalTokenizer.tokenize(query));
		if (queryTokens.isEmpty()) {
			return List.of();
		}
		List<ScoredChunk> scored = new ArrayList<>();
		for (ResearchChunk chunk : corpus) {
			Set<String> chunkTokens = new HashSet<>(
					AdvancedRagLexicalTokenizer.tokenize(chunk.text()));
			int matches = 0;
			for (String token : queryTokens) {
				if (chunkTokens.contains(token)) {
					matches++;
				}
			}
			if (matches > 0) {
				scored.add(new ScoredChunk(chunk, matches));
			}
		}
		return sortedLimited(scored, limit);
	}

	static List<ScoredChunk> bm25(List<ResearchChunk> corpus, String query, double k1,
			double b, int limit) {
		requireLimit(limit);
		if (!Double.isFinite(k1) || k1 < 0 || !Double.isFinite(b) || b < 0 || b > 1) {
			throw new IllegalArgumentException("Invalid BM25 parameters");
		}
		if (corpus.isEmpty()) {
			return List.of();
		}
		Map<ChunkId, List<String>> tokens = new LinkedHashMap<>();
		Map<String, Integer> documentFrequency = new HashMap<>();
		long totalLength = 0;
		for (ResearchChunk chunk : corpus) {
			List<String> chunkTokens = AdvancedRagLexicalTokenizer.tokenize(chunk.text());
			tokens.put(chunk.id(), chunkTokens);
			totalLength += chunkTokens.size();
			for (String token : new HashSet<>(chunkTokens)) {
				documentFrequency.merge(token, 1, Integer::sum);
			}
		}
		double averageLength = (double) totalLength / corpus.size();
		if (averageLength == 0) {
			return List.of();
		}
		Set<String> queryTokens = new LinkedHashSet<>(
				AdvancedRagLexicalTokenizer.tokenize(query));
		if (queryTokens.isEmpty()) {
			return List.of();
		}
		int n = corpus.size();
		List<ScoredChunk> scored = new ArrayList<>();
		for (ResearchChunk chunk : corpus) {
			List<String> chunkTokens = tokens.get(chunk.id());
			Map<String, Integer> frequencies = new HashMap<>();
			for (String token : chunkTokens) {
				frequencies.merge(token, 1, Integer::sum);
			}
			double score = 0;
			double lengthFactor = k1 * (1 - b + b * chunkTokens.size() / averageLength);
			for (String token : queryTokens) {
				int tf = frequencies.getOrDefault(token, 0);
				int df = documentFrequency.getOrDefault(token, 0);
				if (tf == 0 || df == 0) {
					continue;
				}
				double idf = Math.log(1 + (n - df + 0.5) / (df + 0.5));
				score += idf * (tf * (k1 + 1) / (tf + lengthFactor));
			}
			if (score > 0) {
				scored.add(new ScoredChunk(chunk, score));
			}
		}
		return sortedLimited(scored, limit);
	}

	static List<ScoredChunk> syntheticDense(List<ResearchChunk> corpus, String query,
			int dimensions, int limit) {
		requireLimit(limit);
		if (dimensions < 2 || dimensions > 1024) {
			throw new IllegalArgumentException("Invalid synthetic dense dimensions");
		}
		double[] queryVector = vectorize(query, dimensions);
		double queryNorm = norm(queryVector);
		List<ScoredChunk> scored = new ArrayList<>(corpus.size());
		for (ResearchChunk chunk : corpus) {
			double[] chunkVector = vectorize(chunk.text(), dimensions);
			double denominator = queryNorm * norm(chunkVector);
			double cosine = denominator == 0 ? 0 : dot(queryVector, chunkVector) / denominator;
			if (!Double.isFinite(cosine)) {
				throw new IllegalStateException("Non-finite synthetic dense score");
			}
			scored.add(new ScoredChunk(chunk, cosine));
		}
		return sortedLimited(scored, limit);
	}

	static List<ScoredChunk> reciprocalRankFusion(List<List<ScoredChunk>> channels,
			List<Double> weights, int k, int limit) {
		requireLimit(limit);
		if (channels.size() != weights.size() || k < 1) {
			throw new IllegalArgumentException("Invalid RRF inputs");
		}
		Map<ChunkId, ResearchChunk> chunks = new LinkedHashMap<>();
		Map<ChunkId, Double> scores = new HashMap<>();
		for (int channelIndex = 0; channelIndex < channels.size(); channelIndex++) {
			double weight = weights.get(channelIndex);
			if (!Double.isFinite(weight) || weight < 0) {
				throw new IllegalArgumentException("RRF weights must be finite and non-negative");
			}
			Set<ChunkId> seen = new HashSet<>();
			int rank = 0;
			for (ScoredChunk item : channels.get(channelIndex)) {
				if (!seen.add(item.chunk().id())) {
					continue;
				}
				rank++;
				chunks.putIfAbsent(item.chunk().id(), item.chunk());
				scores.merge(item.chunk().id(), weight / (k + rank), Double::sum);
			}
		}
		List<ScoredChunk> fused = new ArrayList<>(chunks.size());
		for (ChunkId id : chunks.keySet()) {
			double score = scores.getOrDefault(id, 0.0);
			if (!Double.isFinite(score)) {
				throw new IllegalStateException("Non-finite RRF score");
			}
			fused.add(new ScoredChunk(chunks.get(id), score));
		}
		return sortedLimited(fused, limit);
	}

	private static double[] vectorize(String text, int dimensions) {
		double[] vector = new double[dimensions];
		for (String token : AdvancedRagLexicalTokenizer.tokenize(text)) {
			byte[] digest = sha256(token);
			int index = ((digest[0] & 0xff) << 8 | digest[1] & 0xff) % dimensions;
			vector[index] += (digest[2] & 1) == 0 ? 1 : -1;
		}
		double norm = norm(vector);
		if (norm > 0) {
			for (int index = 0; index < vector.length; index++) {
				vector[index] /= norm;
			}
		}
		return vector;
	}

	private static double dot(double[] left, double[] right) {
		double sum = 0;
		for (int index = 0; index < left.length; index++) {
			sum += left[index] * right[index];
		}
		return sum;
	}

	private static double norm(double[] vector) {
		double sum = 0;
		for (double value : vector) {
			sum += value * value;
		}
		return Math.sqrt(sum);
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

	private static List<ScoredChunk> sortedLimited(List<ScoredChunk> scored, int limit) {
		scored.sort(ORDER);
		return List.copyOf(scored.subList(0, Math.min(limit, scored.size())));
	}

	private static void requireLimit(int limit) {
		if (limit < 1) {
			throw new IllegalArgumentException("Limit must be positive");
		}
	}
}
