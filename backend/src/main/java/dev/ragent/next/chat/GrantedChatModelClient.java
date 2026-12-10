package dev.ragent.next.chat;

import java.time.Duration;
import java.util.List;

final class GrantedChatModelClient implements ChatModelClient {

	private final ChatModelClient delegate;
	private final DispatchProfile dispatchProfile;
	private final ChatMode mode;

	GrantedChatModelClient(ChatModelClient delegate, ChatMode mode, String grantKey, String provider,
			String model, String systemPrompt) {
		if (grantKey == null || grantKey.isBlank()) {
			throw new IllegalArgumentException("A persistent grant key is required");
		}
		if (mode == ChatMode.FAKE) {
			throw new IllegalArgumentException("Fake mode does not use a persistent grant");
		}
		this.delegate = delegate;
		this.mode = mode;
		this.dispatchProfile = new DispatchProfile(mode, grantKey, provider, model,
				systemPrompt == null ? "" : systemPrompt);
	}

	@Override
	public ChatModelCall start(ChatModelRequest request, Duration timeout) {
		return delegate.start(request, timeout);
	}

	@Override
	public DispatchProfile dispatchProfile() {
		return dispatchProfile;
	}

	@Override
	public String prepareMessage(ChatRequest request, String normalizedMessage) {
		return delegate.prepareMessage(request, normalizedMessage);
	}

	@Override
	public ChatMode mode() {
		return mode;
	}

	@Override
	public List<ChatFixture> fixtures() {
		return delegate.fixtures();
	}
}
