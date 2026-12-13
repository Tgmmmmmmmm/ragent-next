package dev.ragent.next.knowledge;

import java.util.List;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class KnowledgeSearchService {

	private static final int DEFAULT_LIMIT = 5;
	private static final int MAX_LIMIT = 5;
	public static final int MAX_QUERY_CODE_POINTS = 2000;

	private final JdbcClient jdbc;
	private final KnowledgeEmbeddingClient embeddings;
	private final KnowledgeEmbeddingProperties properties;

	KnowledgeSearchService(JdbcClient jdbc, KnowledgeEmbeddingClient embeddings,
			KnowledgeEmbeddingProperties properties) {
		this.jdbc = jdbc;
		this.embeddings = embeddings;
		this.properties = properties;
	}

	public List<KnowledgeSearchHit> search(UUID accountId, UUID knowledgeBaseId,
			KnowledgeSearchRequest request) {
		return search(accountId, knowledgeBaseId, request, null);
	}

	public List<KnowledgeSearchHit> search(UUID accountId, UUID knowledgeBaseId,
			KnowledgeSearchRequest request, Duration timeout) {
		String query = normalizeQuery(request == null ? null : request.query());
		int limit = request == null || request.limit() == null ? DEFAULT_LIMIT : request.limit();
		if (limit < 1 || limit > MAX_LIMIT) {
			throw KnowledgeApiException.badRequest("invalid_limit",
					"Search limit must be between 1 and 5.");
		}
		requireAuthorizedBase(accountId, knowledgeBaseId);
		Duration queryTimeout = boundedQueryTimeout(timeout, properties.timeout());
		KnowledgeEmbeddingClient.EmbeddingResult result = queryTimeout == null
				? embeddings.embed(List.of(query))
				: embeddings.embed(List.of(query), Instant.now().plus(queryTimeout));
		requireAuthorizedBase(accountId, knowledgeBaseId);
		if (result.vectors().size() != 1) {
			throw new IllegalStateException("Embedding count did not match the search query");
		}
		var identity = result.identity();
		return jdbc.sql("""
				select d.id as document_id, d.filename, v.id as version_id, c.id as chunk_id,
					c.chunk_index, c.content_text, c.start_offset, c.end_offset,
					1 - (c.embedding <=> cast(:embedding as vector)) as score
				from knowledge_base b
				join account active_account
					on active_account.id = b.account_id and active_account.enabled
				join knowledge_document d
					on d.knowledge_base_id = b.id and d.account_id = b.account_id
				join knowledge_document_version v
					on v.id = d.active_version_id and v.document_id = d.id
				join knowledge_chunk c on c.version_id = v.id
				where b.id = :knowledgeBaseId
					and b.account_id = :accountId
					and d.account_id = :accountId
					and d.status = 'READY'
					and v.status = 'READY'
					and v.embedding_provider = :provider
					and v.embedding_model = :model
					and v.embedding_model_digest = :digest
					and v.embedding_dimension = :dimension
					and v.embedding_input_strategy = :inputStrategy
				order by c.embedding <=> cast(:embedding as vector), c.chunk_index
				limit :limit
				""")
			.param("accountId", accountId)
			.param("knowledgeBaseId", knowledgeBaseId)
			.param("provider", identity.provider())
			.param("model", identity.model())
			.param("digest", identity.digest())
			.param("dimension", identity.dimension())
			.param("inputStrategy", identity.inputStrategy())
			.param("embedding", KnowledgeVectors.literal(result.vectors().getFirst()))
			.param("limit", limit)
			.query((rs, row) -> new KnowledgeSearchHit(
					rs.getObject("document_id", UUID.class), rs.getString("filename"),
					rs.getObject("version_id", UUID.class),
					rs.getObject("chunk_id", UUID.class), rs.getInt("chunk_index"),
					rs.getString("content_text"), rs.getInt("start_offset"),
					rs.getInt("end_offset"), rs.getDouble("score")))
			.list();
	}

	private void requireAuthorizedBase(UUID accountId, UUID knowledgeBaseId) {
		boolean exists = jdbc.sql("""
				select exists (
					select 1
					from knowledge_base b
					join account a on a.id = b.account_id
					where b.id = :knowledgeBaseId and b.account_id = :accountId
						and a.enabled
				)
				""")
			.param("knowledgeBaseId", knowledgeBaseId)
			.param("accountId", accountId)
			.query(Boolean.class)
			.single();
		if (!exists) {
			throw KnowledgeApiException.notFound();
		}
	}

	private static String normalizeQuery(String rawQuery) {
		if (rawQuery == null || rawQuery.isBlank()) {
			throw KnowledgeApiException.badRequest("invalid_query", "Search query must not be blank.");
		}
		String query = rawQuery.strip();
		if (query.codePointCount(0, query.length()) > MAX_QUERY_CODE_POINTS) {
			throw KnowledgeApiException.badRequest("invalid_query",
					"Search query must be at most 2000 Unicode characters.");
		}
		return query;
	}

	static Duration boundedQueryTimeout(Duration timeout, Duration embeddingTimeout) {
		if (timeout == null || timeout.compareTo(embeddingTimeout) <= 0) {
			return timeout;
		}
		return embeddingTimeout;
	}
}
