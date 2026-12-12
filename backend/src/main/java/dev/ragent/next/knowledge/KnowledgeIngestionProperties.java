package dev.ragent.next.knowledge;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("app.knowledge.ingestion")
public record KnowledgeIngestionProperties(int targetCodePoints, int maxCodePoints,
		int overlapCodePoints, int maxChunksPerDocument, int maxChunksPerAccount,
		Duration deadline, Duration shutdownTimeout, boolean recoverInterruptedOnStartup) {

	public KnowledgeIngestionProperties {
		if (targetCodePoints < 1 || maxCodePoints < targetCodePoints
				|| overlapCodePoints < 0 || overlapCodePoints >= targetCodePoints) {
			throw new IllegalArgumentException("Invalid knowledge chunk bounds");
		}
		if (maxChunksPerDocument < 1 || maxChunksPerDocument > 256
				|| maxChunksPerAccount < maxChunksPerDocument) {
			throw new IllegalArgumentException("Invalid knowledge chunk limits");
		}
		deadline = deadline == null ? Duration.ofSeconds(120) : deadline;
		shutdownTimeout = shutdownTimeout == null ? Duration.ofSeconds(10) : shutdownTimeout;
		if (deadline.isNegative() || deadline.isZero()
				|| deadline.compareTo(Duration.ofMinutes(5)) > 0
				|| shutdownTimeout.isNegative() || shutdownTimeout.isZero()
				|| shutdownTimeout.compareTo(Duration.ofSeconds(30)) > 0) {
			throw new IllegalArgumentException("Invalid knowledge ingestion deadlines");
		}
	}
}
