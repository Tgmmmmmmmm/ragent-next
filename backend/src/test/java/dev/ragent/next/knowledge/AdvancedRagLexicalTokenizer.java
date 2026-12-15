package dev.ragent.next.knowledge;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class AdvancedRagLexicalTokenizer {

	private AdvancedRagLexicalTokenizer() {
	}

	static List<String> tokenize(String text) {
		List<String> tokens = new ArrayList<>();
		int offset = 0;
		while (offset < text.length()) {
			int codePoint = text.codePointAt(offset);
			if (isHan(codePoint)) {
				List<Integer> run = new ArrayList<>();
				while (offset < text.length()) {
					int current = text.codePointAt(offset);
					if (!isHan(current)) {
						break;
					}
					run.add(current);
					offset += Character.charCount(current);
				}
				for (int index = 0; index < run.size(); index++) {
					tokens.add(new String(Character.toChars(run.get(index))));
					if (index + 1 < run.size()) {
						tokens.add(new String(Character.toChars(run.get(index)))
								+ new String(Character.toChars(run.get(index + 1))));
					}
				}
				continue;
			}
			if (Character.isLetterOrDigit(codePoint)) {
				int start = offset;
				while (offset < text.length()) {
					int current = text.codePointAt(offset);
					if (Character.isLetterOrDigit(current) && !isHan(current)) {
						offset += Character.charCount(current);
						continue;
					}
					if (isSeparator(current) && hasFollowingWordCharacter(text, offset + 1)) {
						offset++;
						continue;
					}
					break;
				}
				tokens.add(text.substring(start, offset).toLowerCase(Locale.ROOT));
				continue;
			}
			offset += Character.charCount(codePoint);
		}
		return List.copyOf(tokens);
	}

	private static boolean hasFollowingWordCharacter(String text, int offset) {
		if (offset >= text.length()) {
			return false;
		}
		int codePoint = text.codePointAt(offset);
		return Character.isLetterOrDigit(codePoint) && !isHan(codePoint);
	}

	private static boolean isSeparator(int codePoint) {
		return codePoint == '-' || codePoint == '_' || codePoint == '.'
				|| codePoint == '/';
	}

	private static boolean isHan(int codePoint) {
		return Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN;
	}
}
