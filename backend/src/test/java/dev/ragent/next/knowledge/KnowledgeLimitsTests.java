package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class KnowledgeLimitsTests {

	private static final long MIB = 1024L * 1024L;

	@Test
	void enforcesAccountAndGlobalKnowledgeBaseLimits() {
		assertThatCode(() -> KnowledgeLimits.checkCreate(usage(
				KnowledgeLimits.MAX_KNOWLEDGE_BASES_PER_ACCOUNT - 1, 0)))
			.doesNotThrowAnyException();
		assertCode(() -> KnowledgeLimits.checkCreate(usage(
				KnowledgeLimits.MAX_KNOWLEDGE_BASES_PER_ACCOUNT, 0)),
				"knowledge_base_limit");

		assertThatCode(() -> KnowledgeLimits.checkCreate(usage(
				0, KnowledgeLimits.MAX_KNOWLEDGE_BASES_GLOBAL - 1)))
			.doesNotThrowAnyException();
		assertCode(() -> KnowledgeLimits.checkCreate(usage(
				0, KnowledgeLimits.MAX_KNOWLEDGE_BASES_GLOBAL)),
				"global_knowledge_base_limit");
	}

	@Test
	void enforcesDocumentAndVersionCaps() {
		assertThatCode(() -> KnowledgeLimits.checkUpload(uploadUsage(
				0, 0, KnowledgeLimits.MAX_DOCUMENTS_PER_ACCOUNT - 1, 0, 0, 0, 0, 0), 1))
			.doesNotThrowAnyException();
		assertCode(() -> KnowledgeLimits.checkUpload(uploadUsage(
				0, 0, KnowledgeLimits.MAX_DOCUMENTS_PER_ACCOUNT, 0, 0, 0, 0, 0), 1),
				"document_limit");
		assertCode(() -> KnowledgeLimits.checkUpload(uploadUsage(
				0, 0, 0, KnowledgeLimits.MAX_DOCUMENTS_GLOBAL, 0, 0, 0, 0), 1),
				"global_document_limit");
		assertCode(() -> KnowledgeLimits.checkUpload(uploadUsage(
				0, 0, 0, 0, KnowledgeLimits.MAX_VERSIONS_PER_DOCUMENT, 0, 0, 0), 1),
				"version_limit");
		assertCode(() -> KnowledgeLimits.checkUpload(uploadUsage(
				0, 0, 0, 0, 0, KnowledgeLimits.MAX_VERSIONS_GLOBAL, 0, 0), 1),
				"global_version_limit");
	}

	@Test
	void enforcesAccountAndGlobalRawByteLimits() {
		assertThatCode(() -> KnowledgeLimits.checkUpload(uploadUsage(
				0, 0, 0, 0, 0, 0, MIB - 1, 0), 1))
			.doesNotThrowAnyException();
		assertCode(() -> KnowledgeLimits.checkUpload(uploadUsage(
				0, 0, 0, 0, 0, 0, MIB, 0), 1), "account_storage_limit");
		assertThatCode(() -> KnowledgeLimits.checkUpload(uploadUsage(
				0, 0, 0, 0, 0, 0, 0, KnowledgeLimits.MAX_RAW_BYTES_GLOBAL - 1), 1))
			.doesNotThrowAnyException();
		assertCode(() -> KnowledgeLimits.checkUpload(uploadUsage(
				0, 0, 0, 0, 0, 0, 0, KnowledgeLimits.MAX_RAW_BYTES_GLOBAL), 1),
				"global_storage_limit");
	}

	private static KnowledgeLimits.Usage usage(long accountBases, long globalBases) {
		return new KnowledgeLimits.Usage(accountBases, globalBases, 0, 0, 0, 0, 0, 0);
	}

	private static KnowledgeLimits.Usage uploadUsage(long accountBases, long globalBases,
			long accountDocuments, long globalDocuments, long documentVersions,
			long globalVersions, long accountBytes, long globalBytes) {
		return new KnowledgeLimits.Usage(accountBases, globalBases, accountDocuments,
				globalDocuments, documentVersions, globalVersions, accountBytes, globalBytes);
	}

	private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable call,
			String code) {
		assertThatThrownBy(call)
			.isInstanceOf(KnowledgeApiException.class)
			.extracting(exception -> ((KnowledgeApiException) exception).code())
			.isEqualTo(code);
	}

}
