package dev.ragent.next.chat;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class ChatModelConfiguration {

	@Bean
	ChatModelClient chatModelClient(ChatModeProperties modeProperties, StubModelProperties stubProperties,
			LiveModelProperties liveProperties, ChatProperties chatProperties,
			ChatUiProperties uiProperties, DeterministicFakeResponder fakeResponder, Clock clock) {
		if (modeProperties.mode() == ChatMode.LIVE) {
			throw new IllegalStateException(
					"Live mode is disabled until F-11/F-12 implements the persistent grant and budget contract");
		}
		validateTimeouts(modeProperties.mode(), chatProperties, uiProperties);
		if (modeProperties.mode() == ChatMode.LIVE && chatProperties.maxConcurrent() != 1) {
			throw new IllegalStateException("Live mode requires max-concurrent=1");
		}
		return switch (modeProperties.mode()) {
			case FAKE -> new FakeChatModelClient(fakeResponder);
			case STUB -> stubClient(modeProperties, stubProperties, clock);
			case LIVE -> liveClient(modeProperties, liveProperties, chatProperties, clock);
		};
	}

	private void validateTimeouts(ChatMode mode, ChatProperties chatProperties, ChatUiProperties uiProperties) {
		if (mode == ChatMode.LIVE) {
			if (chatProperties.deadline().compareTo(Duration.ofSeconds(30)) > 0
					|| chatProperties.emissionTimeout().compareTo(Duration.ofSeconds(35)) > 0
					|| uiProperties.streamTimeout().compareTo(Duration.ofSeconds(40)) > 0) {
				throw new IllegalStateException("Live timeout exceeds the approved 30/35/40 second bounds");
			}
			return;
		}
		if (chatProperties.emissionTimeout().compareTo(Duration.ofSeconds(20)) >= 0
				|| uiProperties.streamTimeout().compareTo(Duration.ofSeconds(20)) >= 0) {
			throw new IllegalStateException("Fake and Stub timeouts must stay below the 20 second proxy timeout");
		}
	}

	private ChatModelClient stubClient(ChatModeProperties modeProperties, StubModelProperties properties,
			Clock clock) {
		URI uri = validateStubUrl(properties.baseUrl(), properties.allowedHost());
		requirePositive(properties.connectTimeout(), "stub connect-timeout");
		requirePositive(properties.responseTimeout(), "stub response-timeout");
		if (properties.model() == null || properties.model().isBlank()
				|| properties.dummyKey() == null || properties.dummyKey().isBlank()) {
			throw new IllegalStateException("Stub mode requires model and dummy key");
		}
		ChatCallBudget.Policy policy = new ChatCallBudget.Policy(
				clock.instant().plus(Duration.ofMinutes(15)),
				properties.maxCalls(), properties.maxInputTokens(), properties.maxOutputTokens(),
				properties.maxCostUsd(), properties.inputUsdPerToken(), properties.outputUsdPerToken());
		WebClientChatModelClient delegate = new WebClientChatModelClient(uri.toString(), properties.model(),
				modeProperties.systemPrompt(), properties.dummyKey(), properties.connectTimeout(),
				properties.responseTimeout(), properties.maxOutputTokens());
		return new BudgetedChatModelClient(delegate,
				new ChatCallBudget(policy, modeProperties.systemPrompt(), clock), ChatMode.STUB);
	}

	private ChatModelClient liveClient(ChatModeProperties modeProperties, LiveModelProperties properties,
			ChatProperties chatProperties, Clock clock) {
		LiveGrantLoader.LiveModelSettings settings = new LiveGrantLoader().load(properties.grantFile(),
				properties.apiKeyFile(), clock, chatProperties.deadline());
		WebClientChatModelClient delegate = new WebClientChatModelClient(settings.baseUrl(), settings.model(),
				modeProperties.systemPrompt(), settings.apiKey(), settings.connectTimeout(),
				settings.responseTimeout(), settings.maxOutputTokens());
		return new BudgetedChatModelClient(delegate,
				new ChatCallBudget(settings.budgetPolicy(), modeProperties.systemPrompt(), clock), ChatMode.LIVE,
				settings.allowedFixtures());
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
