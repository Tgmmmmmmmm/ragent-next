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
	void rejectsStopWordsAndCorpusWideFixtureTermsAsEvidence() {
		KnowledgeSearchService search = mock(KnowledgeSearchService.class);
		when(search.search(eq(ACCOUNT_ID), eq(KNOWLEDGE_BASE_ID), any(KnowledgeSearchRequest.class),
				eq(TIMEOUT)))
			.thenReturn(List.of(
					hit("Synthetic account help. The password is reset on the sign-in page.", 0.61),
					hit("Synthetic privacy guide. Data is private to the account.", 0.55),
					hit("Synthetic shipping guide. Delivery is available.", 0.49),
					hit("Synthetic warranty guide. Defects are excluded.", 0.47),
					hit("Synthetic refund guide. Refunds are available.", 0.45)));

		List<RagEvidence> evidence = new KnowledgeRagRetriever(search)
			.retrieve(ACCOUNT_ID, KNOWLEDGE_BASE_ID,
					"What is the synthetic loyalty reward expiration period?", 5, TIMEOUT);

		assertThat(evidence).isEmpty();
	}

	@Test
	void stemmedContentOverlapSupportsParaphrasedEvidence() {
		KnowledgeSearchService search = mock(KnowledgeSearchService.class);
		UUID expectedDocument = UUID.randomUUID();
		when(search.search(eq(ACCOUNT_ID), eq(KNOWLEDGE_BASE_ID), any(KnowledgeSearchRequest.class),
				eq(TIMEOUT)))
			.thenReturn(List.of(
					hit(expectedDocument,
							"Synthetic warranty. Unauthorized repair is excluded and water damage is not covered.",
							0.47),
					hit(0.44), hit(0.42), hit(0.40), hit(0.38)));

		List<RagEvidence> evidence = new KnowledgeRagRetriever(search)
			.retrieve(ACCOUNT_ID, KNOWLEDGE_BASE_ID, "Are unauthorized repairs covered?", 5, TIMEOUT);

		assertThat(evidence).extracting(RagEvidence::documentId).contains(expectedDocument);
	}

	@Test
	void strongVectorScoreWithoutContentOverlapIsRejected() {
		KnowledgeSearchService search = mock(KnowledgeSearchService.class);
		when(search.search(eq(ACCOUNT_ID), eq(KNOWLEDGE_BASE_ID), any(KnowledgeSearchRequest.class),
				eq(TIMEOUT)))
			.thenReturn(List.of(hit("Synthetic material with equivalent meaning.", 0.71)));

		List<RagEvidence> evidence = new KnowledgeRagRetriever(search)
			.retrieve(ACCOUNT_ID, KNOWLEDGE_BASE_ID, "Unrelated wording here", 5, TIMEOUT);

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
