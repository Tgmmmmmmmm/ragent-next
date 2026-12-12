package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.ObjectMapper;

@EnabledIfEnvironmentVariable(named = "RAGENT_OLLAMA_ADMISSION_URL", matches = ".+")
class RealOllamaAdmissionTests {

	private static final String MODEL = "qwen3-embedding:0.6b";
	private static final String DIGEST =
			"ac6da0dfba84a81fdbfbaf330198c33cd77c4cdfc53e8bc50eb581914a15621d";

	@Test
	void producesFixedDimensionBilingualRetrievalAndBoundedLatency() {
		KnowledgeEmbeddingProperties properties = new KnowledgeEmbeddingProperties(
				"ollama", System.getenv("RAGENT_OLLAMA_ADMISSION_URL"), MODEL, DIGEST,
				1024, Duration.ofSeconds(30), 4);
		KnowledgeEmbeddingClient client = new OllamaKnowledgeEmbeddingClient(properties,
				new ObjectMapper());
		List<String> documents = List.of(
				"Synthetic refunds are available within thirty days.",
				"Synthetic express shipping takes one business day.",
				"Synthetic electronics include a twelve-month warranty.",
				"合成售后工单在两个工作日内首次响应。",
				"合成订单发货后只能按退货流程处理。",
				"服务密钥不得提交到源代码仓库。");

		long coldStartNanos = System.nanoTime();
		var documentVectors = client.embed(documents).vectors();
		long coldStartMillis = Duration.ofNanos(System.nanoTime() - coldStartNanos).toMillis();
		assertThat(documentVectors).hasSize(6).allSatisfy(vector -> assertThat(vector).hasSize(1024));
		assertThat(coldStartMillis).isLessThanOrEqualTo(30_000);

		long hotQueryNanos = System.nanoTime();
		float[] englishQuery = client.embed(List.of("How long is the warranty?"))
			.vectors().getFirst();
		long englishQueryMillis = Duration.ofNanos(System.nanoTime() - hotQueryNanos).toMillis();
		assertThat(bestIndex(documentVectors, englishQuery)).isEqualTo(2);

		float[] chineseQuery = client.embed(List.of("售后工单多久响应？"))
			.vectors().getFirst();
		assertThat(bestIndex(documentVectors, chineseQuery)).isEqualTo(3);
		assertThat(englishQueryMillis).isLessThanOrEqualTo(3_000);

		List<String> batch = new ArrayList<>();
		for (int index = 0; index < 20; index++) {
			batch.add("Synthetic manual paragraph " + index
					+ " explains account, shipping, refund and warranty operations.");
		}
		long batchNanos = System.nanoTime();
		assertThat(client.embed(batch).vectors()).hasSize(20);
		long batchMillis = Duration.ofNanos(System.nanoTime() - batchNanos).toMillis();
		assertThat(batchMillis).isLessThanOrEqualTo(120_000);

		System.out.printf("OLLAMA_ADMISSION coldStartMillis=%d englishQueryMillis=%d batch20Millis=%d%n",
				coldStartMillis, englishQueryMillis, batchMillis);
	}

	private static int bestIndex(List<float[]> vectors, float[] query) {
		int best = -1;
		double bestScore = Double.NEGATIVE_INFINITY;
		for (int index = 0; index < vectors.size(); index++) {
			double score = cosine(vectors.get(index), query);
			if (score > bestScore) {
				best = index;
				bestScore = score;
			}
		}
		return best;
	}

	private static double cosine(float[] left, float[] right) {
		double dot = 0;
		double leftNorm = 0;
		double rightNorm = 0;
		for (int index = 0; index < left.length; index++) {
			dot += left[index] * right[index];
			leftNorm += left[index] * left[index];
			rightNorm += right[index] * right[index];
		}
		return dot / Math.sqrt(leftNorm * rightNorm);
	}
}
