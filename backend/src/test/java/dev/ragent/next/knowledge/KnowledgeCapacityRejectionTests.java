package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class KnowledgeCapacityRejectionTests extends KnowledgeIntegrationTest {

	@Test
	void rejectedUploadReturnsExplicitBusyInsteadOfCreatedSemantics() throws Exception {
		UUID accountId = createAccount("knowledge-capacity");
		UUID knowledgeBaseId = knowledge.create(accountId, "Capacity library").id();
		assertThat(ingestion.shutdownAndAwait(System.nanoTime()
				+ java.util.concurrent.TimeUnit.SECONDS.toNanos(2))).isTrue();

		assertThatThrownBy(() -> knowledge.upload(accountId, knowledgeBaseId, "busy.txt",
				"Synthetic busy".getBytes(StandardCharsets.UTF_8)))
			.isInstanceOf(KnowledgeApiException.class)
			.extracting(exception -> ((KnowledgeApiException) exception).code())
			.isEqualTo("ingestion_busy");
	}
}
