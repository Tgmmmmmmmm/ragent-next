package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class RagRetrievalMetricsTests {

	@Test
	void distinguishesAnyHitFromAllEvidenceAndUsesFirstExpectedRank() {
		UUID first = UUID.randomUUID();
		UUID second = UUID.randomUUID();
		UUID distractor = UUID.randomUUID();

		RagRetrievalMetrics.Result partial = RagRetrievalMetrics.calculate(
				List.of(distractor, first), Set.of(first, second));
		RagRetrievalMetrics.Result complete = RagRetrievalMetrics.calculate(
				List.of(distractor, first, second), Set.of(first, second));
		RagRetrievalMetrics.Result empty = RagRetrievalMetrics.calculate(
				List.of(), Set.of(first, second));

		assertThat(partial).isEqualTo(new RagRetrievalMetrics.Result(true, false, 2, 0.5));
		assertThat(complete).isEqualTo(new RagRetrievalMetrics.Result(true, true, 2, 0.5));
		assertThat(empty).isEqualTo(new RagRetrievalMetrics.Result(false, false, 0, 0));
	}
}
