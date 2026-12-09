package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LiveGrantLoaderTests {

	private static final Instant NOW = Instant.parse("2026-12-09T00:00:00Z");
	private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

	@TempDir
	private Path tempDirectory;

	@Test
	void liveModeRequiresBothExplicitFiles() {
		assertThatThrownBy(() -> new LiveGrantLoader().load("", "", CLOCK))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("grant-file and api-key-file");
	}

	@Test
	void loadsAValidBoundedHttpsGrantAndInjectedSecret() throws Exception {
		Path keyFile = write("provider-key", "synthetic-secret-value");
		Path grantFile = write("grant.json", grant("https://provider.example", "provider.example"));

		LiveGrantLoader.LiveModelSettings settings = new LiveGrantLoader().load(grantFile.toString(),
				keyFile.toString(), CLOCK);

		assertThat(settings.baseUrl()).isEqualTo("https://provider.example");
		assertThat(settings.model()).isEqualTo("synthetic-model");
		assertThat(settings.apiKey()).isEqualTo("synthetic-secret-value");
		assertThat(settings.budgetPolicy().maxCalls()).isEqualTo(4);
	}

	@Test
	void rejectsHttpOrMismatchedTargetAndExpiredGrant() throws Exception {
		Path keyFile = write("provider-key", "synthetic-secret-value");
		Path httpGrant = write("http-grant.json", grant("http://provider.example", "provider.example"));
		assertThatThrownBy(() -> new LiveGrantLoader().load(httpGrant.toString(), keyFile.toString(), CLOCK))
			.isInstanceOf(IllegalStateException.class);

		Path mismatchGrant = write("mismatch-grant.json",
				grant("https://provider.example", "other.example"));
		assertThatThrownBy(() -> new LiveGrantLoader().load(mismatchGrant.toString(), keyFile.toString(), CLOCK))
			.isInstanceOf(IllegalStateException.class);

		Path expiredGrant = write("expired-grant.json", """
				{
				  "baseUrl": "https://provider.example",
				  "allowedHost": "provider.example",
				  "model": "synthetic-model",
				  "expiresAt": "2026-12-08T00:00:00Z",
				  "maxCalls": 4,
				  "maxInputTokens": 4096,
				  "maxOutputTokens": 512,
				  "maxCostUsd": 0.10,
				  "inputUsdPerToken": 0.000001,
				  "outputUsdPerToken": 0.000002,
				  "connectTimeout": "PT5S",
				  "responseTimeout": "PT10S"
				}
				""");
		assertThatThrownBy(() -> new LiveGrantLoader().load(expiredGrant.toString(), keyFile.toString(), CLOCK))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("expired");
	}

	@Test
	void rejectsGrantValidityAndTimeoutsAboveTheApprovedBounds() throws Exception {
		Path keyFile = write("provider-key", "synthetic-secret-value");
		Path longGrant = write("long-grant.json",
				grant("https://provider.example", "provider.example")
					.replace("2026-12-09T00:10:00Z", "2026-12-09T00:15:01Z"));
		assertThatThrownBy(() -> new LiveGrantLoader().load(longGrant.toString(), keyFile.toString(), CLOCK))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("15 minute");

		Path slowConnectGrant = write("slow-connect-grant.json",
				grant("https://provider.example", "provider.example")
					.replace("\"connectTimeout\": \"PT5S\"", "\"connectTimeout\": \"PT5.001S\""));
		assertThatThrownBy(
				() -> new LiveGrantLoader().load(slowConnectGrant.toString(), keyFile.toString(), CLOCK))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("approved");
	}

	@Test
	void rejectsNonCanonicalLiveTargets() throws Exception {
		Path keyFile = write("provider-key", "synthetic-secret-value");
		for (String baseUrl : List.of("https://provider.example/?query=yes",
				"https://provider.example/v1", "https://provider.example:8443",
				"https://user@provider.example")) {
			Path grantFile = write("target-" + baseUrl.hashCode() + ".json",
					grant(baseUrl, "provider.example"));
			assertThatThrownBy(
					() -> new LiveGrantLoader().load(grantFile.toString(), keyFile.toString(), CLOCK))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("approved HTTPS target");
		}
	}

	private Path write(String name, String value) throws Exception {
		Path path = tempDirectory.resolve(name);
		Files.writeString(path, value);
		return path;
	}

	private String grant(String baseUrl, String allowedHost) {
		return """
				{
				  "baseUrl": "%s",
				  "allowedHost": "%s",
				  "model": "synthetic-model",
				  "expiresAt": "2026-12-09T00:10:00Z",
				  "maxCalls": 4,
				  "maxInputTokens": 4096,
				  "maxOutputTokens": 512,
				  "maxCostUsd": 0.10,
				  "inputUsdPerToken": 0.000001,
				  "outputUsdPerToken": 0.000002,
				  "connectTimeout": "PT5S",
				  "responseTimeout": "PT10S"
				}
				""".formatted(baseUrl, allowedHost);
	}
}
