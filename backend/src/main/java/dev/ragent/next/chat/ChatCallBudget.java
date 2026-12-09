package dev.ragent.next.chat;

import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import dev.ragent.next.chat.ChatModelClient.ChatModelRequest;

final class ChatCallBudget {

	record Policy(
			Instant expiresAt,
			int maxCalls,
			int maxInputTokens,
			int maxOutputTokens,
			BigDecimal maxCostUsd,
			BigDecimal inputUsdPerToken,
			BigDecimal outputUsdPerToken) {
	}

	record Reservation(long inputTokens, int outputTokens, BigDecimal worstCaseCost) {
	}

	private final Policy policy;
	private final String systemPrompt;
	private final Clock clock;
	private final Object lock = new Object();
	private int callsUsed;
	private BigDecimal costReserved = BigDecimal.ZERO;
	private boolean halted;

	ChatCallBudget(Policy policy, String systemPrompt, Clock clock) {
		this.policy = policy;
		this.systemPrompt = systemPrompt;
		this.clock = clock;
	}

	Optional<Reservation> tryReserve(ChatModelRequest request) {
		long inputUpperBound = estimateInputTokens(request);
		BigDecimal worstCaseCost = policy.inputUsdPerToken()
			.multiply(BigDecimal.valueOf(inputUpperBound), MathContext.DECIMAL128)
			.add(policy.outputUsdPerToken().multiply(BigDecimal.valueOf(policy.maxOutputTokens()),
					MathContext.DECIMAL128));
		synchronized (lock) {
			if (halted || !clock.instant().isBefore(policy.expiresAt()) || callsUsed >= policy.maxCalls()
					|| inputUpperBound > policy.maxInputTokens()
					|| worstCaseCost.compareTo(policy.maxCostUsd()) > 0
					|| costReserved.add(worstCaseCost).compareTo(policy.maxCostUsd()) > 0) {
				return Optional.empty();
			}
			callsUsed++;
			costReserved = costReserved.add(worstCaseCost);
			return Optional.of(new Reservation(inputUpperBound, policy.maxOutputTokens(), worstCaseCost));
		}
	}

	boolean usageWithinReservation(Reservation reservation, ChatModelClient.Usage usage) {
		if (!usage.known()) {
			return true;
		}
		boolean withinReservation = usage.inputTokens() != null && usage.outputTokens() != null
				&& usage.inputTokens() >= 0 && usage.inputTokens() <= reservation.inputTokens()
				&& usage.outputTokens() >= 0 && usage.outputTokens() <= reservation.outputTokens();
		if (!withinReservation) {
			synchronized (lock) {
				halted = true;
			}
			return false;
		}
		BigDecimal actualCost = policy.inputUsdPerToken()
			.multiply(BigDecimal.valueOf(usage.inputTokens()), MathContext.DECIMAL128)
			.add(policy.outputUsdPerToken().multiply(BigDecimal.valueOf(usage.outputTokens()),
					MathContext.DECIMAL128));
		if (actualCost.compareTo(reservation.worstCaseCost()) > 0) {
			synchronized (lock) {
				halted = true;
			}
			return false;
		}
		synchronized (lock) {
			costReserved = costReserved.subtract(reservation.worstCaseCost()).add(actualCost);
		}
		return true;
	}

	long estimateInputTokens(ChatModelRequest request) {
		long bytes = utf8Length(systemPrompt) + utf8Length(request.message());
		List<ChatStore.TurnRecord> history = request.history();
		for (ChatStore.TurnRecord turn : history) {
			bytes += utf8Length(turn.userMessage()) + utf8Length(turn.assistantMessage());
		}
		// One provider token cannot encode fewer than one UTF-8 byte. Add protocol/message overhead.
		return bytes + ((long) history.size() * 2 + 2) * 16 + 64;
	}

	private long utf8Length(String value) {
		return value.getBytes(StandardCharsets.UTF_8).length;
	}
}
