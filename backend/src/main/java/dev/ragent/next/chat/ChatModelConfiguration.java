package dev.ragent.next.chat;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class ChatModelConfiguration {

	@Bean
	ChatModelClient chatModelClient(ChatModeProperties modeProperties, StubModelProperties stubProperties,
			LiveModelProperties liveProperties, ChatProperties chatProperties,
			ChatUiProperties uiProperties, DeterministicFakeResponder fakeResponder) {
		validateTimeouts(modeProperties.mode(), chatProperties, uiProperties);
		if (modeProperties.mode() == ChatMode.LIVE && chatProperties.maxConcurrent() != 1) {
			throw new IllegalStateException("Live mode requires max-concurrent=1");
		}
		return switch (modeProperties.mode()) {
			case FAKE -> new FakeChatModelClient(fakeResponder);
			case STUB -> stubClient(modeProperties, stubProperties, chatProperties);
			case LIVE -> liveClient(modeProperties, liveProperties, chatProperties);
		};
	}

	private void validateTimeouts(ChatMode mode, ChatProperties chatProperties, ChatUiProperties uiProperties) {
		if (mode == ChatMode.LIVE) {
			if (chatProperties.deadline().compareTo(Duration.ofSeconds(120)) > 0
					|| chatProperties.emissionTimeout().compareTo(Duration.ofSeconds(125)) > 0
					|| uiProperties.streamTimeout().compareTo(Duration.ofSeconds(130)) > 0
					|| chatProperties.emissionTimeout().compareTo(chatProperties.deadline()) <= 0
					|| uiProperties.streamTimeout().compareTo(chatProperties.emissionTimeout()) <= 0) {
				throw new IllegalStateException(
						"Live timeout exceeds the approved resource bounds or ordering");
			}
			return;
		}
		if (chatProperties.emissionTimeout().compareTo(Duration.ofSeconds(20)) >= 0
				|| uiProperties.streamTimeout().compareTo(Duration.ofSeconds(20)) >= 0) {
			throw new IllegalStateException("Fake and Stub timeouts must stay below the 20 second proxy timeout");
		}
	}

	private ChatModelClient stubClient(ChatModeProperties modeProperties, StubModelProperties properties,
			ChatProperties chatProperties) {
		URI uri = validateStubUrl(properties.baseUrl(), properties.allowedHost());
		requirePositive(properties.connectTimeout(), "stub connect-timeout");
		requirePositive(properties.responseTimeout(), "stub response-timeout");
		if (properties.model() == null || properties.model().isBlank()
				|| properties.dummyKey() == null || properties.dummyKey().isBlank()
				|| properties.grantKey() == null || properties.grantKey().isBlank()) {
			throw new IllegalStateException("Stub mode requires model, dummy key and synthetic grant key");
		}
		WebClientChatModelClient delegate = new WebClientChatModelClient(uri.toString(), properties.model(),
				modeProperties.systemPrompt(), properties.dummyKey(), properties.connectTimeout(),
				properties.responseTimeout(), properties.maxOutputTokens());
		return new GrantedChatModelClient(delegate, ChatMode.STUB, properties.grantKey(), uri.getHost(),
				properties.model(), modeProperties.systemPrompt(), chatProperties.deadline(),
				"SYNTHETIC_ONLY");
	}

	private ChatModelClient liveClient(ChatModeProperties modeProperties, LiveModelProperties properties,
			ChatProperties chatProperties) {
		if (!ProductLiveContract.EGRESS_MODE.equals(properties.egressMode())) {
			throw new IllegalStateException(
					"Live mode requires the restricted Compose TLS egress profile");
		}
		if (properties.grantKey() == null || properties.grantKey().isBlank()) {
			throw new IllegalStateException("Live mode requires an explicit product grant key");
		}
		requirePositive(properties.connectTimeout(), "live connect-timeout");
		requirePositive(properties.responseTimeout(), "live response-timeout");
		if (properties.connectTimeout().compareTo(Duration.ofSeconds(5)) > 0
				|| properties.responseTimeout().compareTo(chatProperties.deadline()) > 0) {
			throw new IllegalStateException("Live transport timeouts exceed the approved bounds");
		}
		String apiKey = new LiveApiKeyLoader().load(properties.apiKeyFile());
		WebClientChatModelClient delegate = new WebClientChatModelClient(
				ProductLiveContract.CHAT_COMPLETIONS_URI.toString(), ProductLiveContract.MODEL,
				modeProperties.systemPrompt(), apiKey, properties.connectTimeout(),
				properties.responseTimeout(), chatProperties.maxOutputTokens());
		return new GrantedChatModelClient(delegate, ChatMode.LIVE, properties.grantKey(),
				ProductLiveContract.PROVIDER_HOST, ProductLiveContract.MODEL,
				modeProperties.systemPrompt(), chatProperties.deadline(),
				ProductLiveContract.DATA_POLICY);
	}

	private URI validateStubUrl(String value, String allowedHost) {
		URI uri;
		try {
			uri = URI.create(value);
		}
		catch (IllegalArgumentException exception) {
			throw new IllegalStateException("Stub base URL is invalid", exception);
		}
		if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
				|| allowedHost == null
				|| !uri.getHost().toLowerCase(Locale.ROOT).equals(allowedHost.toLowerCase(Locale.ROOT))
				|| uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
				|| (uri.getPath() != null && !uri.getPath().isEmpty() && !"/".equals(uri.getPath()))) {
			throw new IllegalStateException("Stub base URL is outside the internal approved target");
		}
		return uri;
	}

	private void requirePositive(Duration value, String name) {
		if (value == null || !value.isPositive()) {
			throw new IllegalStateException(name + " must be positive");
		}
	}
}
