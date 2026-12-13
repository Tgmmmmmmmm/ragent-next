package dev.ragent.next.application;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.ragent.next.chat.RagEvidence;
import dev.ragent.next.chat.RagRetriever;
import dev.ragent.next.knowledge.KnowledgeSearchHit;
import dev.ragent.next.knowledge.KnowledgeSearchRequest;
import dev.ragent.next.knowledge.KnowledgeSearchService;
import org.springframework.stereotype.Component;

@Component
public class KnowledgeRagRetriever implements RagRetriever {

	private static final double LEXICAL_SCORE = 0.45;
	private static final double MIN_WEIGHTED_MATCHES = 1.0;
	private static final double MIN_COVERAGE = 0.50;
	private static final Pattern ENGLISH_TOKEN = Pattern.compile("[a-z0-9]{2,}");
	private static final Set<String> ENGLISH_STOP_WORDS = Set.of(
			"a", "an", "and", "another", "are", "as", "at", "be", "been", "before", "but",
			"by", "can", "could", "did", "do", "does", "for", "from", "had", "has",
			"have", "how", "i", "if", "in", "is", "it", "may", "me", "my", "of",
			"on", "or", "our", "should", "so", "that", "the", "their", "them", "then",
			"there", "these", "they", "this", "to", "was", "we", "were", "what",
			"when", "where", "which", "who", "why", "will", "with", "would", "you",
			"your", "long", "take", "commit", "committed");

	private final KnowledgeSearchService search;

	public KnowledgeRagRetriever(KnowledgeSearchService search) {
		this.search = search;
	}

	@Override
	public int maxQueryCodePoints() {
		return KnowledgeSearchService.MAX_QUERY_CODE_POINTS;
	}

	@Override
	public List<RagEvidence> retrieve(UUID accountId, UUID knowledgeBaseId, String query, int limit,
			Duration timeout) {
		List<KnowledgeSearchHit> candidates = search.search(accountId, knowledgeBaseId,
				new KnowledgeSearchRequest(query, limit), timeout);
		Set<String> queryTokens = tokens(query);
		Map<String, Integer> frequencies = new HashMap<>();
		for (KnowledgeSearchHit candidate : candidates) {
			for (String token : tokens(candidate.text())) {
				frequencies.merge(token, 1, Integer::sum);
			}
		}
		double queryWeight = tokenWeight(queryTokens, frequencies);
		return candidates
			.stream()
			.filter(hit -> passesGate(hit, queryTokens, queryWeight, frequencies))
			.map(KnowledgeRagRetriever::evidence)
			.toList();
	}

	private static boolean passesGate(KnowledgeSearchHit hit, Set<String> queryTokens,
			double queryWeight, Map<String, Integer> frequencies) {
		Set<String> matched = new HashSet<>(queryTokens);
		matched.retainAll(tokens(hit.text()));
		double matchedWeight = tokenWeight(matched, frequencies);
		double coverage = queryWeight == 0 ? 0 : matchedWeight / queryWeight;
		return hit.score() >= LEXICAL_SCORE
				&& matchedWeight >= MIN_WEIGHTED_MATCHES
				&& coverage >= MIN_COVERAGE;
	}

	private static double tokenWeight(Set<String> tokens, Map<String, Integer> frequencies) {
		double weight = 0;
		for (String token : tokens) {
			int frequency = frequencies.getOrDefault(token, 1);
			weight += 1.0 / Math.max(1, frequency);
		}
		return weight;
	}

	private static Set<String> tokens(String value) {
		Set<String> tokens = new HashSet<>();
		Matcher words = ENGLISH_TOKEN.matcher(value.toLowerCase(Locale.ROOT));
		while (words.find()) {
			String rawToken = words.group();
			if (ENGLISH_STOP_WORDS.contains(rawToken)) {
				continue;
			}
			String token = stem(rawToken);
			if (!ENGLISH_STOP_WORDS.contains(token)) {
				tokens.add(token);
			}
		}
		String hanOnly = value.codePoints()
			.filter(codePoint -> Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN)
			.collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
			.toString();
		for (int index = 1; index < hanOnly.length(); index++) {
			tokens.add(hanOnly.substring(index - 1, index + 1));
		}
		return tokens;
	}

	private static String stem(String token) {
		if (token.length() > 4 && token.endsWith("ies")) {
			return token.substring(0, token.length() - 3) + "y";
		}
		if (token.length() > 4 && token.endsWith("ing")) {
			return token.substring(0, token.length() - 3);
		}
		if (token.length() > 3 && token.endsWith("ed")) {
			return token.substring(0, token.length() - 2);
		}
		if (token.length() > 3 && token.endsWith("es")) {
			return token.substring(0, token.length() - 2);
		}
		if (token.length() > 3 && token.endsWith("s")) {
			return token.substring(0, token.length() - 1);
		}
		return token;
	}

	private static RagEvidence evidence(KnowledgeSearchHit hit) {
		return new RagEvidence(hit.documentId(), hit.versionId(), hit.chunkId(), hit.filename(),
				hit.text(), hit.startOffset(), hit.endOffset(), hit.score());
	}
}
