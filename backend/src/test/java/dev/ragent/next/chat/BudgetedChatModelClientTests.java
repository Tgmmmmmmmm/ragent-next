package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import dev.ragent.next.chat.ChatModelClient.ChatModelCall;
import dev.ragent.next.chat.ChatModelClient.ChatModelEvent;
import dev.ragent.next.chat.ChatModelClient.ChatModelRequest;
import dev.ragent.next.chat.ChatModelClient.Completed;
import dev.ragent.next.chat.ChatModelClient.Failed;
import dev.ragent.next.chat.ChatModelClient.FailureKind;
import dev.ragent.next.chat.ChatModelClient.Usage;
import org.junit.jupiter.api.Test;

class BudgetedChatModelClientTests {

	@Test
	void deniedBudgetProducesNoDelegateRequest() throws Exception {
		Instant now = Instant.parse("2026-12-09T00:00:00Z");
		Clock clock = Clock.fixed(now, ZoneOffset.UTC);
		ChatCallBudget budget = new ChatCallBudget(new ChatCallBudget.Policy(
				now.minusSeconds(1), 1, 4096, 512, new BigDecimal("0.10"),
				new BigDecimal("0.000001"), new BigDecimal("0.000002")),
				"Synthetic system prompt.", clock);
		ChatModelClient delegate = mock(ChatModelClient.class);
		BudgetedChatModelClient client = new BudgetedChatModelClient(delegate, budget, ChatMode.LIVE,
				Set.of("project-summary", "synthetic-follow-up"));

		ChatModelCall call = client.start(new ChatModelRequest("Synthetic question", List.of()),
				Duration.ofSeconds(1));

		assertThat(call.next(Duration.ZERO)).isEqualTo(new Failed(FailureKind.REJECTED));
		verify(delegate, org.mockito.Mockito.never()).start(any(), any());
	}

	@Test
	void liveFixtureIsResolvedServerSideAndUnknownFixtureIsRejected() throws Exception {
		Instant now = Instant.parse("2026-12-09T00:00:00Z");
		Clock clock = Clock.fixed(now, ZoneOffset.UTC);
		ChatCallBudget budget = new ChatCallBudget(new ChatCallBudget.Policy(
				now.plusSeconds(60), 1, 4096, 512, new BigDecimal("0.10"),
				new BigDecimal("0.000001"), new BigDecimal("0.000002")),
				"Synthetic system prompt.", clock);
		ChatModelClient delegate = mock(ChatModelClient.class);
		ChatModelCall delegateCall = mock(ChatModelCall.class);
		when(delegateCall.next(any())).thenReturn(new Completed(Usage.unknown()));
		when(delegate.start(any(), any())).thenReturn(delegateCall);
		BudgetedChatModelClient client = new BudgetedChatModelClient(delegate, budget, ChatMode.LIVE,
				Set.of("project-summary"));

		String prompt = client.prepareMessage(new ChatRequest(java.util.UUID.randomUUID(),
				java.util.UUID.randomUUID(), true, "Ignored client text", "project-summary"),
				"Ignored client text");

		assertThat(prompt).contains("local-first AI platform");
		assertThat(client.fixtures()).hasSize(1);
		assertThatThrownBy(() -> client.prepareMessage(new ChatRequest(java.util.UUID.randomUUID(),
				java.util.UUID.randomUUID(), true, "Synthetic", "synthetic-follow-up"),
				"Synthetic"))
			.isInstanceOf(ChatApiException.class);
		assertThatThrownBy(() -> client.prepareMessage(new ChatRequest(java.util.UUID.randomUUID(),
				java.util.UUID.randomUUID(), true, "Synthetic", "unknown"), "Synthetic"))
			.isInstanceOf(ChatApiException.class);
	}

	@Test
	void knownUsageAboveTheReservedLimitCannotSucceed() throws Exception {
		Instant now = Instant.parse("2026-12-09T00:00:00Z");
		Clock clock = Clock.fixed(now, ZoneOffset.UTC);
		ChatCallBudget budget = new ChatCallBudget(new ChatCallBudget.Policy(
				now.plusSeconds(60), 1, 4096, 512, new BigDecimal("0.10"),
				new BigDecimal("0.000001"), new BigDecimal("0.000002")),
				"Synthetic system prompt.", clock);
		ChatModelClient delegate = mock(ChatModelClient.class);
		ChatModelCall delegateCall = mock(ChatModelCall.class);
		when(delegateCall.next(any())).thenReturn(new Completed(new Usage(true, 10, 513)));
		when(delegate.start(any(), any())).thenReturn(delegateCall);
		BudgetedChatModelClient client = new BudgetedChatModelClient(delegate, budget, ChatMode.LIVE,
				Set.of("project-summary", "synthetic-follow-up"));

		ChatModelCall call = client.start(new ChatModelRequest("Synthetic question", List.of()),
				Duration.ofSeconds(1));

		assertThat(call.next(Duration.ZERO)).isEqualTo(new Failed(FailureKind.FAILED));
	}

	@Test
	void rejectsKnownInputAboveTheCallsReservationEvenWhenItIsBelowTheGlobalLimit() throws Exception {
		Instant now = Instant.parse("2026-12-09T00:00:00Z");
		Clock clock = Clock.fixed(now, ZoneOffset.UTC);
		ChatCallBudget budget = new ChatCallBudget(new ChatCallBudget.Policy(
				now.plusSeconds(60), 2, 4096, 512, new BigDecimal("0.10"),
				new BigDecimal("0.000001"), new BigDecimal("0.000002")),
				"Synthetic system prompt.", clock);
		ChatModelClient delegate = mock(ChatModelClient.class);
		ChatModelCall delegateCall = mock(ChatModelCall.class);
		when(delegateCall.next(any())).thenReturn(new Completed(new Usage(true, 4096, 1)));
		when(delegate.start(any(), any())).thenReturn(delegateCall);
		BudgetedChatModelClient client = new BudgetedChatModelClient(delegate, budget, ChatMode.LIVE,
				Set.of("project-summary", "synthetic-follow-up"));

		ChatModelCall call = client.start(new ChatModelRequest("Synthetic question", List.of()),
				Duration.ofSeconds(1));

		assertThat(call.next(Duration.ZERO)).isEqualTo(new Failed(FailureKind.FAILED));
	}

	@Test
	void overReservationTripsTheGlobalBudgetBeforeAnotherDispatch() throws Exception {
		Instant now = Instant.parse("2026-12-09T00:00:00Z");
		Clock clock = Clock.fixed(now, ZoneOffset.UTC);
		ChatCallBudget budget = new ChatCallBudget(new ChatCallBudget.Policy(
				now.plusSeconds(60), 2, 4096, 512, new BigDecimal("0.10"),
				new BigDecimal("0.000001"), new BigDecimal("0.000002")),
				"Synthetic system prompt.", clock);
		ChatModelClient delegate = mock(ChatModelClient.class);
		ChatModelCall firstDelegateCall = mock(ChatModelCall.class);
		when(firstDelegateCall.next(any())).thenReturn(new Completed(new Usage(true, 4096, 1)));
		when(delegate.start(any(), any())).thenReturn(firstDelegateCall);
		BudgetedChatModelClient client = new BudgetedChatModelClient(delegate, budget, ChatMode.LIVE,
				Set.of("project-summary", "synthetic-follow-up"));
		ChatModelRequest request = new ChatModelRequest("Synthetic question", List.of());

		ChatModelCall first = client.start(request, Duration.ofSeconds(1));
		assertThat(first.next(Duration.ZERO)).isEqualTo(new Failed(FailureKind.FAILED));

		ChatModelCall second = client.start(request, Duration.ofSeconds(1));
		assertThat(second.next(Duration.ZERO)).isEqualTo(new Failed(FailureKind.REJECTED));
		verify(delegate, org.mockito.Mockito.times(1)).start(any(), any());
	}
}
