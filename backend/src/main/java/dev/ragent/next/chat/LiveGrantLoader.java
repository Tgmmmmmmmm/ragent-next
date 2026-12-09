package dev.ragent.next.chat;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class LiveGrantLoader {

	private static final String PROVIDER_HOST = "api.deepseek.com";
	private static final String PROVIDER_MODEL = "deepseek-flash";
	private static final BigDecimal MIN_INPUT_USD_PER_TOKEN = new BigDecimal("0.0000003");
	private static final BigDecimal MIN_OUTPUT_USD_PER_TOKEN = new BigDecimal("0.0000012");

	record LiveModelSettings(
			String baseUrl,
			String model,
			String apiKey,
			Duration connectTimeout,
			Duration responseTimeout,
			Duration deadline,
			int maxOutputTokens,
			Set<String> allowedFixtures,
			ChatCallBudget.Policy budgetPolicy) {
	}

	private static final long MAX_FILE_BYTES = 16 * 1024;

	private final ObjectMapper objectMapper = new ObjectMapper();

	LiveModelSettings load(String grantFile, String apiKeyFile, Clock clock, Duration runtimeDeadline) {
		if (grantFile == null || grantFile.isBlank() || apiKeyFile == null || apiKeyFile.isBlank()) {
			throw new IllegalStateException("Live mode requires grant-file and api-key-file");
		}
		JsonNode grant = readBoundedJson(Path.of(grantFile));
		String baseUrl = requiredText(grant, "baseUrl");
		String model = requiredText(grant, "model");
		String allowedHost = requiredText(grant, "allowedHost").toLowerCase(Locale.ROOT);
		URI uri = validateLiveUrl(baseUrl, allowedHost);
		if (!PROVIDER_MODEL.equals(model)) {
			throw new IllegalStateException("Live grant model is outside the approved DeepSeek model");
		}
		Set<String> allowedFixtures = requiredFixtures(grant);
		Instant expiresAt = Instant.parse(requiredText(grant, "expiresAt"));
		if (!clock.instant().isBefore(expiresAt)) {
			throw new IllegalStateException("Live grant has expired");
		}
		if (expiresAt.isAfter(clock.instant().plus(Duration.ofMinutes(15)))) {
			throw new IllegalStateException("Live grant exceeds the approved 15 minute validity");
		}
		int maxCalls = requiredInt(grant, "maxCalls");
		int maxInputTokens = requiredInt(grant, "maxInputTokens");
		int maxOutputTokens = requiredInt(grant, "maxOutputTokens");
		BigDecimal maxCostUsd = requiredDecimal(grant, "maxCostUsd");
		BigDecimal inputUsdPerToken = requiredDecimal(grant, "inputUsdPerToken");
		BigDecimal outputUsdPerToken = requiredDecimal(grant, "outputUsdPerToken");
		Duration connectTimeout = Duration.parse(requiredText(grant, "connectTimeout"));
		Duration responseTimeout = Duration.parse(requiredText(grant, "responseTimeout"));
		Duration deadline = Duration.parse(requiredText(grant, "deadline"));
		if (maxCalls < 1 || maxCalls > 4 || maxInputTokens < 1 || maxInputTokens > 4096
				|| maxOutputTokens < 1 || maxOutputTokens > 512
				|| maxCostUsd.signum() <= 0 || maxCostUsd.compareTo(new BigDecimal("0.10")) > 0
				|| inputUsdPerToken.compareTo(MIN_INPUT_USD_PER_TOKEN) < 0
				|| outputUsdPerToken.compareTo(MIN_OUTPUT_USD_PER_TOKEN) < 0
				|| !connectTimeout.isPositive() || !responseTimeout.isPositive()
				|| connectTimeout.compareTo(Duration.ofSeconds(5)) > 0
				|| responseTimeout.compareTo(Duration.ofSeconds(10)) > 0
				|| !deadline.isPositive() || deadline.compareTo(Duration.ofSeconds(30)) > 0) {
			throw new IllegalStateException("Live grant values exceed the approved contract");
		}
		if (!deadline.equals(runtimeDeadline)) {
			throw new IllegalStateException("Live grant deadline does not match the runtime deadline");
		}
		String apiKey = readSecret(Path.of(apiKeyFile));
		return new LiveModelSettings(uri.toString(), model, apiKey, connectTimeout, responseTimeout, deadline,
				maxOutputTokens, allowedFixtures,
				new ChatCallBudget.Policy(expiresAt, maxCalls, maxInputTokens, maxOutputTokens, maxCostUsd,
						inputUsdPerToken, outputUsdPerToken));
	}

	private Set<String> requiredFixtures(JsonNode grant) {
		JsonNode values = grant.path("allowedFixtures");
		if (!values.isArray() || values.isEmpty()) {
			throw new IllegalStateException("Live grant is missing allowedFixtures");
		}
		Set<String> fixtures = new LinkedHashSet<>();
		for (JsonNode value : values) {
			if (!value.isString() || value.asString().isBlank()) {
				throw new IllegalStateException("Live grant has an invalid allowed fixture");
			}
			String fixture = value.asString();
			if (!SyntheticFixtures.isApproved(fixture)) {
				throw new IllegalStateException("Live grant has an unapproved fixture");
			}
			if (!fixtures.add(fixture)) {
				throw new IllegalStateException("Live grant has a duplicate allowed fixture");
			}
		}
		return Set.copyOf(fixtures);
	}

	private JsonNode readBoundedJson(Path path) {
		try {
			if (Files.size(path) > MAX_FILE_BYTES) {
				throw new IllegalStateException("Live grant file is too large");
			}
			return objectMapper.readTree(Files.readString(path, StandardCharsets.UTF_8));
		}
		catch (IOException exception) {
			throw new IllegalStateException("Live grant file cannot be read", exception);
		}
	}

	private String readSecret(Path path) {
		try {
			if (Files.size(path) > 8192) {
				throw new IllegalStateException("Live API key file is too large");
			}
			String value = Files.readString(path, StandardCharsets.UTF_8).strip();
			if (value.isEmpty() || value.chars().anyMatch(Character::isWhitespace)) {
				throw new IllegalStateException("Live API key file is invalid");
			}
			return value;
		}
		catch (IOException exception) {
			throw new IllegalStateException("Live API key file cannot be read", exception);
		}
	}

	private URI validateLiveUrl(String value, String allowedHost) {
		URI uri;
		try {
			uri = URI.create(value);
		}
		catch (IllegalArgumentException exception) {
			throw new IllegalStateException("Live base URL is invalid", exception);
		}
		String host = uri.getHost();
		if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null
				|| !PROVIDER_HOST.equals(host.toLowerCase(Locale.ROOT))
				|| !PROVIDER_HOST.equals(allowedHost)
				|| uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
				|| (uri.getPort() != -1 && uri.getPort() != 443)
				|| (uri.getPath() != null && !uri.getPath().isEmpty() && !"/".equals(uri.getPath()))) {
			throw new IllegalStateException("Live base URL is outside the approved DeepSeek HTTPS target");
		}
		return uri;
	}

	private String requiredText(JsonNode node, String field) {
		JsonNode value = node.path(field);
		if (!value.isString() || value.asString().isBlank()) {
			throw new IllegalStateException("Live grant is missing " + field);
		}
		return value.asString();
	}

	private int requiredInt(JsonNode node, String field) {
		JsonNode value = node.path(field);
		if (!value.isIntegralNumber()) {
			throw new IllegalStateException("Live grant is missing " + field);
		}
		return value.asInt();
	}

	private BigDecimal requiredDecimal(JsonNode node, String field) {
		JsonNode value = node.path(field);
		if (!value.isNumber()) {
			throw new IllegalStateException("Live grant is missing " + field);
		}
		return value.decimalValue();
	}
}
