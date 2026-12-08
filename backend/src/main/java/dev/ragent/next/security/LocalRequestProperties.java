package dev.ragent.next.security;

import java.util.List;

import jakarta.validation.constraints.NotEmpty;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("app.security")
public record LocalRequestProperties(
		@NotEmpty List<String> allowedHosts,
		@NotEmpty List<String> allowedOrigins) {
}
