package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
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
		assertThatThrownBy(() -> new LiveGrantLoader().load("", "", CLOCK, Duration.ofSeconds(30)))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("grant-file and api-key-file");
	}

	@Test
	void loadsAValidBoundedHttpsGrantAndInjectedSecret() throws Exception {
		Path keyFile = write("provider-key", "synthetic-secret-value");
		Path grantFile = write("grant.json", grant("https://api.deepseek.com", "api.deepseek.com"));

		LiveGrantLoader.LiveModelSettings settings = new LiveGrantLoader().load(grantFile.toString(),
				keyFile.toString(), CLOCK, Duration.ofSeconds(30));

		assertThat(settings.baseUrl()).isEqualTo("https://api.deepseek.com");
		assertThat(settings.model()).isEqualTo("deepseek-flash");
		assertThat(settings.apiKey()).isEqualTo("synthetic-secret-value");
		assertThat(settings.budgetPolicy().maxCalls()).isEqualTo(4);
		assertThat(settings.allowedFixtures())
			.containsExactlyInAnyOrder("project-summary", "synthetic-follow-up");
		assertThat(settings.deadline()).isEqualTo(Duration.ofSeconds(30));
	}

	@Test
	void rejectsHttpOrMismatchedTargetAndExpiredGrant() throws Exception {
		Path keyFile = write("provider-key", "synthetic-secret-value");
		Path httpGrant = write("http-grant.json", grant("http://api.deepseek.com", "api.deepseek.com"));
		assertThatThrownBy(() -> new LiveGrantLoader().load(httpGrant.toString(), keyFile.toString(), CLOCK,
				Duration.ofSeconds(30)))
			.isInstanceOf(IllegalStateException.class);

		Path mismatchGrant = write("mismatch-grant.json",
				grant("https://api.deepseek.com", "other.example"));
		assertThatThrownBy(() -> new LiveGrantLoader().load(mismatchGrant.toString(), keyFile.toString(), CLOCK,
				Duration.ofSeconds(30)))
			.isInstanceOf(IllegalStateException.class);

		Path expiredGrant = write("expired-grant.json", """
				{
				  "baseUrl": "https://api.deepseek.com",
				  "allowedHost": "api.deepseek.com",
				  "model": "deepseek-flash",
				  "allowedFixtures": ["project-summary", "synthetic-follow-up"],
				  "deadline": "PT30S",
				  "expiresAt": "2026-12-08T00:00:00Z",
				  "maxCalls": 4,
				  "maxInputTokens": 4096,
				  "maxOutputTokens": 512,
				  "maxCostUsd": 0.10,
				  "inputUsdPerToken": 0.0000003,
				  "outputUsdPerToken": 0.0000012,
				  "connectTimeout": "PT5S",
				  "responseTimeout": "PT10S"
				}
				""");
		assertThatThrownBy(() -> new LiveGrantLoader().load(expiredGrant.toString(), keyFile.toString(), CLOCK,
				Duration.ofSeconds(30)))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("expired");
	}

	@Test
	void rejectsGrantValidityAndTimeoutsAboveTheApprovedBounds() throws Exception {
		Path keyFile = write("provider-key", "synthetic-secret-value");
		Path longGrant = write("long-grant.json",
				grant("https://api.deepseek.com", "api.deepseek.com")
					.replace("2026-12-09T00:10:00Z", "2026-12-09T00:15:01Z"));
		assertThatThrownBy(() -> new LiveGrantLoader().load(longGrant.toString(), keyFile.toString(), CLOCK,
				Duration.ofSeconds(30)))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("15 minute");

		Path slowConnectGrant = write("slow-connect-grant.json",
				grant("https://api.deepseek.com", "api.deepseek.com")
					.replace("\"connectTimeout\": \"PT5S\"", "\"connectTimeout\": \"PT5.001S\""));
		assertThatThrownBy(
				() -> new LiveGrantLoader().load(slowConnectGrant.toString(), keyFile.toString(), CLOCK,
						Duration.ofSeconds(30)))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("approved");
	}

	@Test
	void rejectsNonCanonicalLiveTargets() throws Exception {
		Path keyFile = write("provider-key", "synthetic-secret-value");
		for (String baseUrl : List.of("https://api.deepseek.com/?query=yes",
				"https://api.deepseek.com/v1", "https://api.deepseek.com:8443",
				"https://user@api.deepseek.com")) {
			Path grantFile = write("target-" + baseUrl.hashCode() + ".json",
					grant(baseUrl, "api.deepseek.com"));
			assertThatThrownBy(
					() -> new LiveGrantLoader().load(grantFile.toString(), keyFile.toString(), CLOCK,
							Duration.ofSeconds(30)))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("approved DeepSeek HTTPS target");
		}
	}

	@Test
	void rejectsAnyProviderOrModelOutsideTheFixedDeepSeekTarget() throws Exception {
		Path keyFile = write("provider-key", "synthetic-secret-value");
		Path otherHost = write("other-host.json",
				grant("https://api.example.com", "api.example.com"));
		assertThatThrownBy(() -> new LiveGrantLoader().load(otherHost.toString(), keyFile.toString(), CLOCK,
				Duration.ofSeconds(30)))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("DeepSeek");

		Path otherModel = write("other-model.json",
				grant("https://api.deepseek.com", "api.deepseek.com")
					.replace("\"model\": \"deepseek-flash\"", "\"model\": \"other-model\""));
		assertThatThrownBy(() -> new LiveGrantLoader().load(otherModel.toString(), keyFile.toString(), CLOCK,
				Duration.ofSeconds(30)))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("DeepSeek model");
	}

	@Test
	void rejectsRatesBelowThePeakNonCachedDeepSeekEstimate() throws Exception {
		Path keyFile = write("provider-key", "synthetic-secret-value");
		Path lowInput = write("low-input.json",
				grant("https://api.deepseek.com", "api.deepseek.com")
					.replace("\"inputUsdPerToken\": 0.0000003", "\"inputUsdPerToken\": 0.0000002"));
		assertThatThrownBy(() -> new LiveGrantLoader().load(lowInput.toString(), keyFile.toString(), CLOCK,
				Duration.ofSeconds(30)))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("approved contract");

		Path lowOutput = write("low-output.json",
				grant("https://api.deepseek.com", "api.deepseek.com")
					.replace("\"outputUsdPerToken\": 0.0000012", "\"outputUsdPerToken\": 0.0000011"));
		assertThatThrownBy(() -> new LiveGrantLoader().load(lowOutput.toString(), keyFile.toString(), CLOCK,
				Duration.ofSeconds(30)))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("approved contract");
	}

	@Test
	void bindsTheGrantToApprovedFixturesAndTheRuntimeDeadline() throws Exception {
		Path keyFile = write("provider-key", "synthetic-secret-value");
		Path missingFixtures = write("missing-fixtures.json",
				grant("https://api.deepseek.com", "api.deepseek.com")
					.replace("\"allowedFixtures\": [\"project-summary\", \"synthetic-follow-up\"],", ""));
		assertThatThrownBy(() -> new LiveGrantLoader().load(missingFixtures.toString(), keyFile.toString(), CLOCK,
				Duration.ofSeconds(30)))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("allowedFixtures");

		Path missingDeadline = write("missing-deadline.json",
				grant("https://api.deepseek.com", "api.deepseek.com")
					.replace("\"deadline\": \"PT30S\",", ""));
		assertThatThrownBy(() -> new LiveGrantLoader().load(missingDeadline.toString(), keyFile.toString(), CLOCK,
				Duration.ofSeconds(30)))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("deadline");

		Path unapprovedFixture = write("unapproved-fixture.json",
				grant("https://api.deepseek.com", "api.deepseek.com")
					.replace("\"synthetic-follow-up\"", "\"unapproved-fixture\""));
		assertThatThrownBy(() -> new LiveGrantLoader().load(unapprovedFixture.toString(), keyFile.toString(), CLOCK,
				Duration.ofSeconds(30)))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("unapproved fixture");

		Path duplicateFixture = write("duplicate-fixture.json",
				grant("https://api.deepseek.com", "api.deepseek.com")
					.replace("\"synthetic-follow-up\"", "\"project-summary\""));
		assertThatThrownBy(() -> new LiveGrantLoader().load(duplicateFixture.toString(), keyFile.toString(), CLOCK,
				Duration.ofSeconds(30)))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("duplicate");

		Path grantFile = write("deadline-grant.json",
				grant("https://api.deepseek.com", "api.deepseek.com"));
		assertThatThrownBy(() -> new LiveGrantLoader().load(grantFile.toString(), keyFile.toString(), CLOCK,
				Duration.ofSeconds(29)))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("does not match");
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
				  "model": "deepseek-flash",
				  "allowedFixtures": ["project-summary", "synthetic-follow-up"],
				  "deadline": "PT30S",
				  "expiresAt": "2026-12-09T00:10:00Z",
				  "maxCalls": 4,
				  "maxInputTokens": 4096,
				  "maxOutputTokens": 512,
				  "maxCostUsd": 0.10,
				  "inputUsdPerToken": 0.0000003,
				  "outputUsdPerToken": 0.0000012,
				  "connectTimeout": "PT5S",
				  "responseTimeout": "PT10S"
				}
				""".formatted(baseUrl, allowedHost);
	}
}
