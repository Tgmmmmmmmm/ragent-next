package dev.ragent.next.chat;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Optional;

final class BudgetedChatModelClient implements ChatModelClient {

	private final ChatModelClient delegate;
	private final ChatCallBudget budget;
	private final ChatMode mode;
	private final Set<String> allowedFixtureIds;

	BudgetedChatModelClient(ChatModelClient delegate, ChatCallBudget budget, ChatMode mode) {
		this(delegate, budget, mode, Set.of());
	}

	BudgetedChatModelClient(ChatModelClient delegate, ChatCallBudget budget, ChatMode mode,
			Set<String> allowedFixtureIds) {
		this.delegate = delegate;
		this.budget = budget;
		this.mode = mode;
		this.allowedFixtureIds = Set.copyOf(new LinkedHashSet<>(allowedFixtureIds));
	}

	@Override
	public ChatModelCall start(ChatModelRequest request, Duration timeout) {
		Optional<ChatCallBudget.Reservation> reservation = budget.tryReserve(request);
		if (reservation.isEmpty()) {
			return new ImmediateFailedCall();
		}
		return new BudgetedCall(delegate.start(request, timeout), reservation.get());
	}

	@Override
	public String prepareMessage(ChatRequest request, String normalizedMessage) {
		if (allowedFixtureIds.isEmpty()) {
			return normalizedMessage;
		}
		if (request.fixtureId() == null || request.fixtureId().isBlank()) {
			throw ChatApiException.badRequest("fixture_required",
					"Live mode only accepts an approved synthetic fixture.");
		}
		return SyntheticFixtures.prompt(request.fixtureId(), allowedFixtureIds);
	}

	@Override
	public ChatMode mode() {
		return mode;
	}

	@Override
	public List<ChatFixture> fixtures() {
		return allowedFixtureIds.isEmpty() ? List.of() : SyntheticFixtures.publicViews(allowedFixtureIds);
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
		private final ChatCallBudget.Reservation reservation;
		private boolean usageChecked;

		private BudgetedCall(ChatModelCall delegate, ChatCallBudget.Reservation reservation) {
			this.delegate = delegate;
			this.reservation = reservation;
		}

		@Override
		public ChatModelEvent next(Duration timeout) throws InterruptedException {
			ChatModelEvent event = delegate.next(timeout);
			if (event instanceof Completed completed) {
				if (usageChecked || !budget.usageWithinReservation(reservation, completed.usage())) {
					return new Failed(FailureKind.FAILED);
				}
				usageChecked = true;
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
