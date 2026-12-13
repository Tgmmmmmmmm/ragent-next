package dev.ragent.next.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import dev.ragent.next.chat.RagEvidence;
import dev.ragent.next.knowledge.KnowledgeSearchHit;
import dev.ragent.next.knowledge.KnowledgeSearchRequest;
import dev.ragent.next.knowledge.KnowledgeSearchService;
import org.junit.jupiter.api.Test;

class KnowledgeRagRetrieverTests {

	private static final UUID ACCOUNT_ID = UUID.randomUUID();
	private static final UUID KNOWLEDGE_BASE_ID = UUID.randomUUID();
	private static final Duration TIMEOUT = Duration.ofSeconds(1);

	@Test
	void returnsAllAuthorizedTopFiveEvidenceWithoutLexicalOrScoreFiltering() {
		KnowledgeSearchService search = mock(KnowledgeSearchService.class);
		List<KnowledgeSearchHit> candidates = List.of(
				hit("Synthetic account help. The password is reset on the sign-in page.", 0.61),
				hit("Synthetic privacy guide. Data is private to the account.", 0.55),
				hit("Synthetic shipping guide. Delivery is available.", 0.49),
				hit("Synthetic warranty guide. Defects are excluded.", 0.47),
				hit("Synthetic refund guide. Refunds are available.", 0.45));
		when(search.search(eq(ACCOUNT_ID), eq(KNOWLEDGE_BASE_ID), any(KnowledgeSearchRequest.class),
				eq(TIMEOUT)))
			.thenReturn(candidates);

		List<RagEvidence> evidence = new KnowledgeRagRetriever(search)
			.retrieve(ACCOUNT_ID, KNOWLEDGE_BASE_ID,
					"What is the synthetic loyalty reward expiration period?", 5, TIMEOUT);

		assertThat(evidence).extracting(RagEvidence::chunkId)
			.containsExactlyElementsOf(candidates.stream().map(KnowledgeSearchHit::chunkId).toList());
		assertThat(evidence).extracting(RagEvidence::score)
			.containsExactlyElementsOf(candidates.stream().map(KnowledgeSearchHit::score).toList());
	}

	@Test
	void preservesComplementaryEvidenceFromDifferentDocumentsInRankOrder() {
		KnowledgeSearchService search = mock(KnowledgeSearchService.class);
		KnowledgeSearchHit first = hit(UUID.randomUUID(),
				"Synthetic bicycle warranty lasts two years.", 0.62);
		KnowledgeSearchHit second = hit(UUID.randomUUID(),
				"Overnight synthetic parcel delivery costs 12 USD.", 0.54);
		when(search.search(eq(ACCOUNT_ID), eq(KNOWLEDGE_BASE_ID), any(KnowledgeSearchRequest.class),
				eq(TIMEOUT)))
			.thenReturn(List.of(first, second));

		List<RagEvidence> evidence = new KnowledgeRagRetriever(search)
			.retrieve(ACCOUNT_ID, KNOWLEDGE_BASE_ID,
					"What is the warranty and the overnight parcel price?", 5, TIMEOUT);

		assertThat(evidence).extracting(RagEvidence::documentId)
			.containsExactly(first.documentId(), second.documentId());
	}

	@Test
	void returnsEmptyEvidenceWhenAuthorizedSearchHasNoCandidates() {
		KnowledgeSearchService search = mock(KnowledgeSearchService.class);
		when(search.search(eq(ACCOUNT_ID), eq(KNOWLEDGE_BASE_ID), any(KnowledgeSearchRequest.class),
				eq(TIMEOUT)))
			.thenReturn(List.of());

		List<RagEvidence> evidence = new KnowledgeRagRetriever(search)
			.retrieve(ACCOUNT_ID, KNOWLEDGE_BASE_ID, "No matching evidence", 5, TIMEOUT);

		assertThat(evidence).isEmpty();
	}

	private static KnowledgeSearchHit hit(String text, double score) {
		return hit(UUID.randomUUID(), text, score);
	}

	private static KnowledgeSearchHit hit(double score) {
		return hit(UUID.randomUUID(), "Synthetic unrelated guide.", score);
	}

	private static KnowledgeSearchHit hit(UUID documentId, String text, double score) {
		return new KnowledgeSearchHit(documentId, "synthetic.txt", UUID.randomUUID(),
				UUID.randomUUID(), 0, text, 0, text.length(), score);
	}
}
