package dev.ragent.next.knowledge;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

final class AdvancedRagStudyEmbeddingClient implements KnowledgeEmbeddingClient {

	private final KnowledgeEmbeddingClient delegate;
	private final Set<String> studyQueries = ConcurrentHashMap.newKeySet();
	private final Map<String, EmbeddingResult> queryCache = new ConcurrentHashMap<>();
	private final AtomicInteger delegateCalls = new AtomicInteger();
	private final AtomicInteger queryPhysicalEmbeds = new AtomicInteger();
	private final AtomicInteger queryCacheHits = new AtomicInteger();
	private final AtomicInteger directProbes = new AtomicInteger();

	AdvancedRagStudyEmbeddingClient(KnowledgeEmbeddingClient delegate) {
		this.delegate = delegate;
	}

	void registerQueries(Collection<String> queries) {
		studyQueries.addAll(queries);
	}

	EmbeddingResult probeDirect(String query, Instant deadline) {
		directProbes.incrementAndGet();
		delegateCalls.incrementAndGet();
		return delegate.embed(List.of(query), deadline);
	}

	@Override
	public EmbeddingResult embed(List<String> inputs) {
		return embed(inputs, null);
	}

	@Override
	public synchronized EmbeddingResult embed(List<String> inputs, Instant deadline) {
		if (inputs.size() == 1 && studyQueries.contains(inputs.getFirst())) {
			String query = inputs.getFirst();
			EmbeddingResult cached = queryCache.get(query);
			if (cached != null) {
				queryCacheHits.incrementAndGet();
				return cached;
			}
			queryPhysicalEmbeds.incrementAndGet();
			delegateCalls.incrementAndGet();
			EmbeddingResult result = delegate.embed(inputs, deadline);
			queryCache.put(query, result);
			return result;
		}
		delegateCalls.incrementAndGet();
		return delegate.embed(inputs, deadline);
	}

	@Override
	public Identity identity() {
		return delegate.identity();
	}

	Snapshot snapshot() {
		return new Snapshot(delegateCalls.get(), queryPhysicalEmbeds.get(),
				queryCacheHits.get(), directProbes.get(), queryCache.size());
	}

	record Snapshot(int delegateCalls, int queryPhysicalEmbeds, int queryCacheHits,
			int directProbes, int cachedQueries) {
	}
}
