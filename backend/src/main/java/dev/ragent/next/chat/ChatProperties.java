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
		@Min(1) @Max(500) int maxInputCodePoints,
		@Min(1) @Max(2000) int maxOutputCodePoints,
		@Min(1) @Max(128) int chunkCodePoints,
		@Min(1) @Max(32) int maxConcurrent,
		@NotNull Duration chunkDelay,
		@NotNull Duration deadline,
		@NotNull Duration emissionTimeout) {
}
