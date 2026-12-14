package dev.ragent.next.knowledge;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import dev.ragent.next.knowledge.AdvancedRagScoring.ChunkId;
import dev.ragent.next.knowledge.AdvancedRagScoring.ResearchChunk;

final class AdvancedRagEvaluation {

	private AdvancedRagEvaluation() {
	}

	record SupportRange(String documentId, int startOffset, int endOffset, String quote) {

		SupportRange {
			if (documentId == null || documentId.isBlank()) {
				throw new IllegalArgumentException("Support documentId is required");
			}
			if (startOffset < 0 || endOffset <= startOffset || quote == null || quote.isBlank()) {
				throw new IllegalArgumentException("Invalid support range");
			}
		}
	}

	record RequiredFact(String id, List<SupportRange> alternatives) {

		RequiredFact {
			if (id == null || id.isBlank() || alternatives == null || alternatives.isEmpty()) {
				throw new IllegalArgumentException("Required fact identity and alternatives are required");
			}
			alternatives = List.copyOf(alternatives);
		}
	}

	record Metrics(boolean documentAnyHit, double documentMrr, int requiredFacts,
			int coveredFacts, double factRecall, boolean factAllEvidence, double ndcg,
			int poolCoveredFacts, int candidateToContextLoss, Set<String> coveredFactIds,
			Set<String> missedFactIds, Set<String> lostFactIds) {
	}

	static Metrics evaluate(List<ResearchChunk> corpus, List<ResearchChunk> candidatePool,
			List<ResearchChunk> finalTopK, List<RequiredFact> requiredFacts) {
		if (requiredFacts.isEmpty()) {
			throw new IllegalArgumentException("Answerable evaluation requires Gold facts");
		}
		List<ResearchChunk> top = unique(finalTopK);
		List<ResearchChunk> pool = unique(candidatePool);
		Set<String> covered = coveredFactIds(top, requiredFacts);
		Set<String> poolCovered = coveredFactIds(pool, requiredFacts);
		Set<String> missed = new LinkedHashSet<>();
		Set<String> lost = new LinkedHashSet<>();
		for (RequiredFact fact : requiredFacts) {
			if (!covered.contains(fact.id())) {
				missed.add(fact.id());
			}
			if (poolCovered.contains(fact.id()) && !covered.contains(fact.id())) {
				lost.add(fact.id());
			}
		}

		Set<String> expectedDocuments = new LinkedHashSet<>();
		for (RequiredFact fact : requiredFacts) {
			for (SupportRange support : fact.alternatives()) {
				expectedDocuments.add(support.documentId());
			}
		}
		List<UUID> rankedDocumentIds = top.stream()
			.map(chunk -> stableUuid(chunk.id().documentId()))
			.toList();
		Set<UUID> expectedDocumentIds = new LinkedHashSet<>();
		for (String documentId : expectedDocuments) {
			expectedDocumentIds.add(stableUuid(documentId));
		}
		RagRetrievalMetrics.Result documentMetrics =
				RagRetrievalMetrics.calculate(rankedDocumentIds, expectedDocumentIds);

		int coveredFacts = covered.size();
		double factRecall = (double) coveredFacts / requiredFacts.size();
		boolean allEvidence = coveredFacts == requiredFacts.size();
		double ndcg = ndcgAt5(corpus, top, requiredFacts);
		return new Metrics(documentMetrics.anyHit(), documentMetrics.reciprocalRank(),
				requiredFacts.size(), coveredFacts, factRecall, allEvidence, ndcg,
				poolCovered.size(), poolCovered.size() - coveredFacts,
				Set.copyOf(covered), Set.copyOf(missed), Set.copyOf(lost));
	}

	static Set<String> coveredFactIds(List<ResearchChunk> chunks,
			List<RequiredFact> requiredFacts) {
		Set<String> covered = new LinkedHashSet<>();
		for (RequiredFact fact : requiredFacts) {
			if (anyChunkSupportsFact(chunks, fact)) {
				covered.add(fact.id());
			}
		}
		return covered;
	}

	static boolean anyChunkSupportsFact(List<ResearchChunk> chunks, RequiredFact fact) {
		for (ResearchChunk chunk : chunks) {
			if (chunkSupportsFact(chunk, fact)) {
				return true;
			}
		}
		return false;
	}

	static boolean chunkSupportsFact(ResearchChunk chunk, RequiredFact fact) {
		for (SupportRange support : fact.alternatives()) {
			if (supports(chunk.id(), support)) {
				return true;
			}
		}
		return false;
	}

	static boolean supports(ChunkId chunkId, SupportRange support) {
		return chunkId.documentId().equals(support.documentId())
				&& chunkId.startOffset() <= support.startOffset()
				&& support.endOffset() <= chunkId.endOffset();
	}

	private static double ndcgAt5(List<ResearchChunk> corpus, List<ResearchChunk> top,
			List<RequiredFact> requiredFacts) {
		double dcg = dcgAt5(top, requiredFacts);
		List<ResearchChunk> ideal = new ArrayList<>(unique(corpus));
		ideal.sort(Comparator.comparingInt(
				(ResearchChunk chunk) -> relevance(chunk, requiredFacts))
			.reversed()
			.thenComparing(ResearchChunk::id));
		double idcg = dcgAt5(ideal.subList(0, Math.min(5, ideal.size())), requiredFacts);
		return idcg == 0 ? 0 : dcg / idcg;
	}

	private static double dcgAt5(List<ResearchChunk> ranking, List<RequiredFact> requiredFacts) {
		double dcg = 0;
		for (int index = 0; index < Math.min(5, ranking.size()); index++) {
			int relevance = relevance(ranking.get(index), requiredFacts);
			if (relevance > 0) {
				dcg += (Math.pow(2, relevance) - 1) / (Math.log(index + 2) / Math.log(2));
			}
		}
		return dcg;
	}

	private static int relevance(ResearchChunk chunk, List<RequiredFact> requiredFacts) {
		int relevance = 0;
		for (RequiredFact fact : requiredFacts) {
			if (chunkSupportsFact(chunk, fact)) {
				relevance++;
			}
		}
		return relevance;
	}

	private static List<ResearchChunk> unique(List<ResearchChunk> chunks) {
		LinkedHashMap<ChunkId, ResearchChunk> unique = new LinkedHashMap<>();
		for (ResearchChunk chunk : chunks) {
			unique.putIfAbsent(chunk.id(), chunk);
		}
		return List.copyOf(unique.values());
	}

	private static UUID stableUuid(String value) {
		return UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8));
	}
}
