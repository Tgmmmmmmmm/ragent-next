package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class RagCitationPolicyTests {

	private final RagEvidence first = evidence("first");
	private final RagEvidence second = evidence("second");

	@Test
	void acceptsOnlyProvidedIndexesAndDeduplicatesThem() {
		RagCitationPolicy.Result result = RagCitationPolicy.validate(
				"Supported [2], repeated [2], and [1].", List.of(first, second));

		assertThat(result.valid()).isTrue();
		assertThat(result.citations())
			.extracting(RagCitation::index, citation -> citation.evidence().text())
			.containsExactly(tuple(2, "second"), tuple(1, "first"));
	}

	@Test
	void rejectsInventedIndexesAndExternalUrls() {
		assertThat(RagCitationPolicy.validate("Invented [3]", List.of(first)).valid()).isFalse();
		assertThat(RagCitationPolicy.validate("Supported [1], invented [0]", List.of(first)).valid())
			.isFalse();
		assertThat(RagCitationPolicy.validate("Supported [1], invented [-1]", List.of(first)).valid())
			.isFalse();
		assertThat(RagCitationPolicy.validate("Supported [1], invented [note]", List.of(first)).valid())
			.isFalse();
		assertThat(RagCitationPolicy.validate("Supported [1", List.of(first)).valid()).isFalse();
		assertThat(RagCitationPolicy.validate("See https://example.test [1]", List.of(first)).valid())
			.isFalse();
		assertThat(RagCitationPolicy.validate("No citation", List.of(first)).valid()).isFalse();
		assertThat(RagCitationPolicy.validate(
				"INSUFFICIENT_EVIDENCE but still answering", List.of(first)).valid()).isFalse();
	}

	@Test
	void acceptsAnExplicitInsufficientEvidenceRefusal() {
		RagCitationPolicy.Result result = RagCitationPolicy.validate(
				"INSUFFICIENT_EVIDENCE", List.of(first));

		assertThat(result.valid()).isTrue();
		assertThat(result.refused()).isTrue();
		assertThat(result.citations()).isEmpty();
	}

	private static RagEvidence evidence(String text) {
		return new RagEvidence(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
				"source.md", text, 0, text.length(), 0.9);
	}
}
