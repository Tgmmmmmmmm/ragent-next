package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import dev.ragent.next.chat.ChatModelClient.ChatModelRequest;
import org.junit.jupiter.api.Test;

class ChatCallBudgetTests {

	private static final Instant NOW = Instant.parse("2026-12-09T00:00:00Z");
	private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

	@Test
	void reservesPhysicalCallsAndDoesNotRefundDeniedRequests() {
		ChatCallBudget budget = new ChatCallBudget(policy(NOW.plus(Duration.ofMinutes(15)), 2, 4096,
				BigDecimal.ZERO), "Synthetic system prompt.", CLOCK);
		ChatModelRequest request = new ChatModelRequest("Synthetic question", List.of());

		assertThat(budget.tryReserve(request)).isPresent();
		assertThat(budget.tryReserve(request)).isPresent();
		assertThat(budget.tryReserve(request)).isEmpty();
		assertThat(budget.tryReserve(request)).isEmpty();
	}

	@Test
	void knownUsageKeepsSubsequentCallsWithinTheSameGrant() {
		ChatCallBudget budget = new ChatCallBudget(policy(NOW.plus(Duration.ofMinutes(15)), 4, 4096,
				new BigDecimal("0.10")), "Synthetic system prompt.", CLOCK);
		ChatModelRequest request = new ChatModelRequest("Synthetic question", List.of());
		ChatCallBudget.Reservation first = budget.tryReserve(request).orElseThrow();

		assertThat(budget.usageWithinReservation(first, new ChatModelClient.Usage(true, 7, 2))).isTrue();
		assertThat(budget.tryReserve(request)).isPresent();
	}

	@Test
	void rejectsExpiredInputAndCostCapacityBeforeDispatch() {
		ChatCallBudget expired = new ChatCallBudget(
				policy(NOW, 4, 4096, BigDecimal.ZERO), "Synthetic system prompt.", CLOCK);
		ChatModelRequest request = new ChatModelRequest("Synthetic question", List.of());
		assertThat(expired.tryReserve(request)).isEmpty();

		ChatCallBudget inputLimited = new ChatCallBudget(
				policy(NOW.plus(Duration.ofMinutes(15)), 4, 32, BigDecimal.ZERO),
				"Synthetic system prompt.", CLOCK);
		assertThat(inputLimited.tryReserve(request)).isEmpty();

		ChatCallBudget costLimited = new ChatCallBudget(
				policy(NOW.plus(Duration.ofMinutes(15)), 4, 4096, new BigDecimal("0.00000001")),
				"Synthetic system prompt.", CLOCK);
		assertThat(costLimited.tryReserve(request)).isEmpty();
	}

	@Test
	void estimatesInputWithUtf8BytesAndProtocolOverhead() {
		ChatCallBudget budget = new ChatCallBudget(policy(NOW.plus(Duration.ofMinutes(15)), 4,
				4096, BigDecimal.ZERO), "Synthetic system prompt.", CLOCK);
		long estimate = budget.estimateInputTokens(new ChatModelRequest("Synthetic 中文",
				List.of(new ChatStore.TurnRecord("Synthetic prior", "Synthetic answer"))));

		assertThat(estimate).isGreaterThan("Synthetic 中文".getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
	}

	private ChatCallBudget.Policy policy(Instant expiresAt, int maxCalls, int maxInputTokens,
			BigDecimal maxCost) {
		return new ChatCallBudget.Policy(expiresAt, maxCalls, maxInputTokens, 512, maxCost,
				maxCost.signum() == 0 ? BigDecimal.ZERO : new BigDecimal("0.000000001"),
				maxCost.signum() == 0 ? BigDecimal.ZERO : new BigDecimal("0.000000001"));
	}
}
