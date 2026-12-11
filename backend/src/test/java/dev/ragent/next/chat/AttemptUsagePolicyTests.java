package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;

class AttemptUsagePolicyTests {

	@Test
	void rejectsIncompleteNegativeOrInconsistentUsageBeforeCalculatingCost() {
		assertThatThrownBy(() -> AttemptUsagePolicy.apply(null, 2, 0, 11, 2,
				new BigDecimal("1.00"), new BigDecimal("0.000000006"),
				new BigDecimal("0.0000003"), new BigDecimal("0.0000012")))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> AttemptUsagePolicy.apply(11, -1, 0, 11, 2,
				new BigDecimal("1.00"), new BigDecimal("0.000000006"),
				new BigDecimal("0.0000003"), new BigDecimal("0.0000012")))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> AttemptUsagePolicy.apply(11, 2, 12, 11, 2,
				new BigDecimal("1.00"), new BigDecimal("0.000000006"),
				new BigDecimal("0.0000003"), new BigDecimal("0.0000012")))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void reportsWhetherValidUsageRemainsInsideTheReservation() {
		AttemptUsagePolicy.AppliedUsage within = AttemptUsagePolicy.apply(11, 2, 3, 11, 2,
				new BigDecimal("0.003000000000"), new BigDecimal("0.000000006"),
				new BigDecimal("0.0000003"), new BigDecimal("0.0000012"));
		assertThat(within.actualCost()).isEqualByComparingTo("0.000004818000");
		assertThat(within.withinReservation()).isTrue();

		AttemptUsagePolicy.AppliedUsage outside = AttemptUsagePolicy.apply(11, 3, 3, 11, 2,
				new BigDecimal("0.003000000000"), new BigDecimal("0.000000006"),
				new BigDecimal("0.0000003"), new BigDecimal("0.0000012"));
		assertThat(outside.withinReservation()).isFalse();
	}
}
