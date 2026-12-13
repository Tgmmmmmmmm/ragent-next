package dev.ragent.next.knowledge;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

final class RagRetrievalMetrics {

	private RagRetrievalMetrics() {
	}

	static Result calculate(List<UUID> rankedDocumentIds, Set<UUID> expectedDocumentIds) {
		Set<UUID> expected = Set.copyOf(expectedDocumentIds);
		int firstRank = 0;
		for (int index = 0; index < rankedDocumentIds.size(); index++) {
			if (expected.contains(rankedDocumentIds.get(index))) {
				firstRank = index + 1;
				break;
			}
		}
		boolean anyHit = firstRank > 0;
		boolean allEvidence = !expected.isEmpty()
				&& new HashSet<>(rankedDocumentIds).containsAll(expected);
		return new Result(anyHit, allEvidence, firstRank,
				firstRank == 0 ? 0 : 1.0 / firstRank);
	}

	record Result(boolean anyHit, boolean allEvidence, int firstExpectedRank,
			double reciprocalRank) {
	}
}
