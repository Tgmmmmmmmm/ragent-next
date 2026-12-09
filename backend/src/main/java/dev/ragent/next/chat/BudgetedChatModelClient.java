package dev.ragent.next.chat;

import java.time.Duration;
import java.util.List;

final class BudgetedChatModelClient implements ChatModelClient {

	private final ChatModelClient delegate;
	private final ChatCallBudget budget;
	private final ChatMode mode;
	private final boolean fixtureRequired;

	BudgetedChatModelClient(ChatModelClient delegate, ChatCallBudget budget, ChatMode mode,
			boolean fixtureRequired) {
		this.delegate = delegate;
		this.budget = budget;
		this.mode = mode;
		this.fixtureRequired = fixtureRequired;
	}

	@Override
	public ChatModelCall start(ChatModelRequest request, Duration timeout) {
		if (!budget.tryReserve(request)) {
			return new ImmediateFailedCall();
		}
		return new BudgetedCall(delegate.start(request, timeout));
	}

	@Override
	public String prepareMessage(ChatRequest request, String normalizedMessage) {
		if (!fixtureRequired) {
			return normalizedMessage;
		}
		if (request.fixtureId() == null || request.fixtureId().isBlank()) {
			throw ChatApiException.badRequest("fixture_required",
					"Live mode only accepts an approved synthetic fixture.");
		}
		return SyntheticFixtures.prompt(request.fixtureId());
	}

	@Override
	public ChatMode mode() {
		return mode;
	}

	@Override
	public List<ChatFixture> fixtures() {
		return fixtureRequired ? SyntheticFixtures.publicViews() : List.of();
	}

	private static final class ImmediateFailedCall implements ChatModelCall {

		@Override
		public ChatModelEvent next(Duration timeout) {
			return new Failed(FailureKind.REJECTED);
		}

		@Override
		public void awaitTransportExit() {
		}

		@Override
		public void close() {
		}
	}

	private final class BudgetedCall implements ChatModelCall {

		private final ChatModelCall delegate;

		private BudgetedCall(ChatModelCall delegate) {
			this.delegate = delegate;
		}

		@Override
		public ChatModelEvent next(Duration timeout) throws InterruptedException {
			ChatModelEvent event = delegate.next(timeout);
			if (event instanceof Completed completed && !budget.usageWithinLimits(completed.usage())) {
				return new Failed(FailureKind.FAILED);
			}
			return event;
		}

		@Override
		public void awaitTransportExit() throws InterruptedException {
			delegate.awaitTransportExit();
		}

		@Override
		public void close() {
			delegate.close();
		}
	}
}
