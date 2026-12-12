package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

class KnowledgeChunkerTests {

	@Test
	void keepsChunksBoundedOrderedAndPositionedInCodePoints() {
		KnowledgeChunker chunker = new KnowledgeChunker(20, 24, 4);
		String text = "Synthetic 😀 manual paragraph one.\n"
				+ "Synthetic 😀 manual paragraph two.\n"
				+ "Synthetic 😀 manual paragraph three.";

		List<KnowledgeChunk> chunks = chunker.chunk(text);

		assertThat(chunks).isNotEmpty();
		int previousStart = -1;
		for (int index = 0; index < chunks.size(); index++) {
			KnowledgeChunk chunk = chunks.get(index);
			assertThat(chunk.index()).isEqualTo(index);
			assertThat(chunk.text().codePointCount(0, chunk.text().length()))
				.isBetween(1, 24);
			assertThat(chunk.startOffset()).isGreaterThan(previousStart);
			assertThat(chunk.endOffset()).isGreaterThan(chunk.startOffset());
			assertThat(text.substring(text.offsetByCodePoints(0, chunk.startOffset()),
					text.offsetByCodePoints(0, chunk.endOffset()))).isEqualTo(chunk.text());
			previousStart = chunk.startOffset();
		}
		assertThat(text.codePointCount(0, text.length())).isEqualTo(chunks.getLast().endOffset());
	}

	@Test
	void prefersParagraphAndSentenceBoundaries() {
		KnowledgeChunker chunker = new KnowledgeChunker(20, 30, 4);

		List<KnowledgeChunk> chunks = chunker.chunk(
				"First synthetic sentence.\nSecond synthetic sentence continues here.");

		assertThat(chunks.getFirst().text()).endsWith("sentence.");
	}
}
