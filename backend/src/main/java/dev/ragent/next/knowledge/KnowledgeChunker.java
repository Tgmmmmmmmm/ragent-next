package dev.ragent.next.knowledge;

import java.util.ArrayList;
import java.util.List;

final class KnowledgeChunker {

	private final int targetCodePoints;
	private final int maxCodePoints;
	private final int overlapCodePoints;

	KnowledgeChunker(int targetCodePoints, int maxCodePoints, int overlapCodePoints) {
		if (targetCodePoints < 1 || maxCodePoints < targetCodePoints
				|| overlapCodePoints < 0 || overlapCodePoints >= targetCodePoints) {
			throw new IllegalArgumentException("Invalid knowledge chunk bounds");
		}
		this.targetCodePoints = targetCodePoints;
		this.maxCodePoints = maxCodePoints;
		this.overlapCodePoints = overlapCodePoints;
	}

	List<KnowledgeChunk> chunk(String text) {
		int total = text.codePointCount(0, text.length());
		List<KnowledgeChunk> chunks = new ArrayList<>();
		int start = 0;
		while (start < total) {
			int preferredEnd = Math.min(total, start + targetCodePoints);
			int maxEnd = Math.min(total, start + maxCodePoints);
			int end = preferredEnd == total
					? total
					: naturalBoundary(text, preferredEnd, maxEnd);
			if (end <= start) {
				end = maxEnd;
			}
			int contentStart = skipWhitespace(text, start, end);
			int contentEnd = trimTrailingWhitespace(text, contentStart, end);
			if (contentEnd > contentStart) {
				int chunkStart = text.offsetByCodePoints(0, contentStart);
				int chunkEnd = text.offsetByCodePoints(0, contentEnd);
				chunks.add(new KnowledgeChunk(chunks.size(), text.substring(chunkStart, chunkEnd),
						contentStart, contentEnd));
			}
			if (end >= total) {
				break;
			}
			int next = Math.max(contentStart + 1, end - overlapCodePoints);
			start = next > start ? next : end;
		}
		return List.copyOf(chunks);
	}

	private int naturalBoundary(String text, int preferredEnd, int maxEnd) {
		int fallback = -1;
		for (int index = maxEnd - 1; index >= preferredEnd; index--) {
			int codePoint = text.codePointAt(text.offsetByCodePoints(0, index));
			if (codePoint == '\n' || codePoint == '\r') {
				return index + 1;
			}
			if (fallback < 0 && isSentenceBoundary(codePoint)) {
				fallback = index + 1;
			}
		}
		if (fallback >= 0) {
			return fallback;
		}
		for (int index = maxEnd - 1; index >= preferredEnd; index--) {
			if (Character.isWhitespace(
					text.codePointAt(text.offsetByCodePoints(0, index)))) {
				return index;
			}
		}
		return maxEnd;
	}

	private static boolean isSentenceBoundary(int codePoint) {
		return codePoint == '.' || codePoint == '!' || codePoint == '?'
				|| codePoint == ';' || codePoint == '。' || codePoint == '！'
				|| codePoint == '？' || codePoint == '；';
	}

	private static int skipWhitespace(String text, int start, int end) {
		int index = start;
		while (index < end
				&& Character.isWhitespace(text.codePointAt(text.offsetByCodePoints(0, index)))) {
			index++;
		}
		return index;
	}

	private static int trimTrailingWhitespace(String text, int start, int end) {
		int index = end;
		while (index > start
				&& Character.isWhitespace(
						text.codePointAt(text.offsetByCodePoints(0, index - 1)))) {
			index--;
		}
		return index;
	}
}
