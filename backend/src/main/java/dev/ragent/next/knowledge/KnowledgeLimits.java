package dev.ragent.next.knowledge;

final class KnowledgeLimits {

	static final int MAX_KNOWLEDGE_BASES_PER_ACCOUNT = 10;
	static final int MAX_DOCUMENTS_PER_ACCOUNT = 100;
	static final int MAX_VERSIONS_PER_DOCUMENT = 10;
	static final int MAX_KNOWLEDGE_BASES_GLOBAL = 1000;
	static final int MAX_DOCUMENTS_GLOBAL = 10000;
	static final int MAX_VERSIONS_GLOBAL = 50000;
	static final long MAX_RAW_BYTES_GLOBAL = 256L * 1024L * 1024L;

	// "RAGENTKW" — distinct from ChatDatabase's instance advisory lock.
	static final long KNOWLEDGE_WRITE_LOCK_KEY = 0x524147454E544B57L;

	private KnowledgeLimits() {
	}

	static void checkCreate(Usage usage) {
		if (usage.accountKnowledgeBases() >= MAX_KNOWLEDGE_BASES_PER_ACCOUNT) {
			throw KnowledgeApiException.limit("knowledge_base_limit",
					"This account has reached its knowledge base limit.");
		}
		if (usage.globalKnowledgeBases() >= MAX_KNOWLEDGE_BASES_GLOBAL) {
			throw KnowledgeApiException.limit("global_knowledge_base_limit",
					"The global knowledge base limit is exhausted.");
		}
	}

	static void checkUpload(Usage usage, long incomingBytes) {
		if (incomingBytes > KnowledgeFilePolicy.MAX_ACCOUNT_BYTES - usage.accountBytes()) {
			throw KnowledgeApiException.accountStorageFull();
		}
		if (incomingBytes > MAX_RAW_BYTES_GLOBAL - usage.globalBytes()) {
			throw KnowledgeApiException.limit("global_storage_limit",
					"The global source-text limit is exhausted.");
		}
		if (usage.accountDocuments() >= MAX_DOCUMENTS_PER_ACCOUNT) {
			throw KnowledgeApiException.limit("document_limit",
					"This account has reached its document limit.");
		}
		if (usage.globalDocuments() >= MAX_DOCUMENTS_GLOBAL) {
			throw KnowledgeApiException.limit("global_document_limit",
					"The global document limit is exhausted.");
		}
		if (usage.documentVersions() >= MAX_VERSIONS_PER_DOCUMENT) {
			throw KnowledgeApiException.limit("version_limit",
					"This document has reached its version limit.");
		}
		if (usage.globalVersions() >= MAX_VERSIONS_GLOBAL) {
			throw KnowledgeApiException.limit("global_version_limit",
					"The global document version limit is exhausted.");
		}
	}

	record Usage(long accountKnowledgeBases, long globalKnowledgeBases,
			long accountDocuments, long globalDocuments, long documentVersions,
			long globalVersions, long accountBytes, long globalBytes) {
	}

}
