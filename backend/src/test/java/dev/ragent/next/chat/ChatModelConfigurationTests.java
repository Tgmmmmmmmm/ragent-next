package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ChatModelConfigurationTests {

	@TempDir
	Path temporaryDirectory;

	@Test
	void liveModeRequiresTheRestrictedEgressProfile() {
		ChatProperties chatProperties = new ChatProperties(8000, 16000, 32768, 4096, 32,
				1, 32, 20, 40, 640, 1280, 480000, Duration.ZERO,
				Duration.ofSeconds(120), Duration.ofSeconds(125));

		assertThatThrownBy(() -> new ChatModelConfiguration().chatModelClient(
				new ChatModeProperties(ChatMode.LIVE, "Chat system prompt."), null,
				new LiveModelProperties("", "product-live", "", Duration.ofSeconds(5),
						Duration.ofSeconds(120)),
				chatProperties, new ChatUiProperties(Duration.ofSeconds(130)), null))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("restricted Compose TLS egress");
	}

	@Test
	void fakeAndStubModesCannotExceedTheStandardProxyTimeout() {
		ChatProperties chatProperties = new ChatProperties(8000, 16000, 32768, 4096, 32, 1, 32,
				20, 40, 640, 1280, 480000, Duration.ZERO, Duration.ofSeconds(10),
				Duration.ofSeconds(20));

		assertThatThrownBy(() -> new ChatModelConfiguration().chatModelClient(
				new ChatModeProperties(ChatMode.FAKE, "Synthetic system prompt."), null, null,
				chatProperties, new ChatUiProperties(Duration.ofSeconds(15)), null))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("20 second proxy timeout");
	}

	@Test
	void productLiveUsesThePersistentGrantPathWithoutFixtureRewriting() throws Exception {
		Path key = temporaryDirectory.resolve("synthetic-api-key");
		Files.writeString(key, "synthetic-test-only-key\n");
		ChatProperties chatProperties = new ChatProperties(8000, 16000, 32768, 4096, 32,
				1, 32, 20, 40, 640, 1280, 480000, Duration.ZERO,
				Duration.ofSeconds(120), Duration.ofSeconds(125));

		ChatModelClient client = new ChatModelConfiguration().chatModelClient(
				new ChatModeProperties(ChatMode.LIVE, "Chat system prompt."), null,
				new LiveModelProperties(key.toString(), "product-live",
						ProductLiveContract.EGRESS_MODE, Duration.ofSeconds(5),
						Duration.ofSeconds(120)),
				chatProperties, new ChatUiProperties(Duration.ofSeconds(130)), null);

		assertThat(client.mode()).isEqualTo(ChatMode.LIVE);
		assertThat(client.dispatchProfile().grantKey()).isEqualTo("product-live");
		assertThat(client.dispatchProfile().provider()).isEqualTo("api.deepseek.com");
		assertThat(client.dispatchProfile().model()).isEqualTo("deepseek-flash");
		assertThat(client.dispatchProfile().dataPolicy())
			.isEqualTo(ProductLiveContract.DATA_POLICY);
		ChatRequest request = new ChatRequest(UUID.randomUUID(), UUID.randomUUID(), false,
				"Ordinary non-sensitive text", null);
		assertThat(client.prepareMessage(request, "Ordinary non-sensitive text"))
			.isEqualTo("Ordinary non-sensitive text");
	}

}
