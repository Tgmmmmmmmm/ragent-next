package dev.ragent.next.chat;

import java.time.Duration;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("app.chat")
public record ChatProperties(
		@Min(1) @Max(8000) int maxInputCodePoints,
		@Min(1) @Max(16000) int maxOutputCodePoints,
		@Min(1) @Max(32768) int maxInputTokens,
		@Min(1) @Max(4096) int maxOutputTokens,
		@Min(32) @Max(32) int chunkCodePoints,
		@Min(1) @Max(2) int maxConcurrent,
		@Min(1) @Max(32) int maxConversations,
		@Min(1) @Max(20) int maxTurnsPerConversation,
		@Min(1) @Max(40) int maxRunsPerConversation,
		@Min(1) @Max(640) int maxGlobalTurns,
		@Min(1) @Max(1280) int maxGlobalRuns,
		@Min(1) @Max(480000) int maxHistoryCodePoints,
		@NotNull Duration chunkDelay,
		@NotNull Duration deadline,
		@NotNull Duration emissionTimeout) {

	public ChatProperties {
		if (chunkDelay.isNegative()) {
			throw new IllegalArgumentException("chunkDelay must not be negative");
		}
		if (!deadline.isPositive() || !emissionTimeout.isPositive()) {
			throw new IllegalArgumentException("Configured durations must be positive");
		}
		if (deadline.compareTo(emissionTimeout) >= 0) {
			throw new IllegalArgumentException("deadline must be shorter than emissionTimeout");
		}
		if (maxGlobalTurns < maxTurnsPerConversation || maxGlobalRuns < maxRunsPerConversation) {
			throw new IllegalArgumentException("Global chat capacity must be at least one conversation's capacity");
		}
		if (maxHistoryCodePoints < maxTurnsPerConversation
				* (maxInputCodePoints + maxOutputCodePoints)) {
			throw new IllegalArgumentException("History capacity is smaller than the approved turn and text limits");
		}
		if (maxOutputTokens > 32768) {
			throw new IllegalArgumentException("Output token limit exceeds the model contract");
		}
	}

}
