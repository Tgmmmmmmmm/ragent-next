package dev.ragent.next.application;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import dev.ragent.next.chat.RagEvidence;
import dev.ragent.next.chat.RagRetriever;
import dev.ragent.next.knowledge.KnowledgeSearchHit;
import dev.ragent.next.knowledge.KnowledgeSearchRequest;
import dev.ragent.next.knowledge.KnowledgeSearchService;
import org.springframework.stereotype.Component;

@Component
public class KnowledgeRagRetriever implements RagRetriever {

	private static final double MIN_SCORE = 0.10;
	private static final double STRONG_SEMANTIC_SCORE = 0.90;

	private final KnowledgeSearchService search;

	public KnowledgeRagRetriever(KnowledgeSearchService search) {
		this.search = search;
	}

	@Override
	public List<RagEvidence> retrieve(UUID accountId, UUID knowledgeBaseId, String query, int limit,
			Duration timeout) {
		return search.search(accountId, knowledgeBaseId, new KnowledgeSearchRequest(query, limit),
				timeout)
			.stream()
			.filter(hit -> hit.score() >= STRONG_SEMANTIC_SCORE
					|| (hit.score() >= MIN_SCORE && overlaps(query, hit.text()) >= 2))
			.map(KnowledgeRagRetriever::evidence)
			.toList();
	}

	private static int overlaps(String query, String evidence) {
		var queryTokens = tokens(query);
		var evidenceTokens = tokens(evidence);
		queryTokens.retainAll(evidenceTokens);
		return queryTokens.size();
	}

	private static java.util.Set<String> tokens(String value) {
		java.util.Set<String> tokens = new java.util.HashSet<>();
		java.util.regex.Matcher words = java.util.regex.Pattern
			.compile("[a-z0-9]{2,}")
			.matcher(value.toLowerCase(java.util.Locale.ROOT));
		while (words.find()) {
			tokens.add(words.group());
		}
		value.codePoints().forEach(codePoint -> {
			if (Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN) {
				tokens.add(new String(Character.toChars(codePoint)));
			}
		});
		String hanOnly = value.codePoints()
			.filter(codePoint -> Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN)
			.collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
			.toString();
		for (int index = 1; index < hanOnly.length(); index++) {
			tokens.add(hanOnly.substring(index - 1, index + 1));
		}
		return tokens;
	}

	private static RagEvidence evidence(KnowledgeSearchHit hit) {
		return new RagEvidence(hit.documentId(), hit.versionId(), hit.chunkId(), hit.filename(),
				hit.text(), hit.startOffset(), hit.endOffset(), hit.score());
	}
}
