package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

class ModelContextSelectorTests {

	@Test
	void selectsTheMostRecentContinuousTurnsInChronologicalOrderWithoutTruncation() {
		ChatStore.TurnRecord newest = new ChatStore.TurnRecord("new user", "new answer");
		ChatStore.TurnRecord previous = new ChatStore.TurnRecord("previous user", "previous answer");
		ChatStore.TurnRecord oldest = new ChatStore.TurnRecord("old user", "old answer");
		int newestOnly = (int) ModelContextSelector.select("system", "current",
				List.of(newest), 32768).estimatedInputTokens();

		ModelContextSelector.Selection selection = ModelContextSelector.select("system",
				"current", List.of(oldest, previous, newest), newestOnly);

		assertThat(selection.history()).containsExactly(newest);
		assertThat(selection.estimatedInputTokens()).isLessThanOrEqualTo(newestOnly);
		assertThat(selection.history().getFirst()).isEqualTo(newest);
	}

	@Test
	void countsSystemCurrentAndUtf8BeforeHistory() {
		ChatStore.TurnRecord turn = new ChatStore.TurnRecord("用户🙂", "回答");
		ModelContextSelector.Selection empty = ModelContextSelector.select("系统", "当前🙂",
				List.of(), 32768);
		ModelContextSelector.Selection selected = ModelContextSelector.select("系统", "当前🙂",
				List.of(turn), 32768);

		assertThat(selected.estimatedInputTokens()).isGreaterThan(empty.estimatedInputTokens());
		assertThat(selected.history()).containsExactly(turn);
	}

	@Test
	void rejectsASystemPromptAndCurrentMessageThatAlreadyExceedTheBudget() {
		assertThatThrownBy(() -> ModelContextSelector.select("large", "current", List.of(), 1))
			.isInstanceOfSatisfying(ChatApiException.class,
					exception -> assertThat(exception.code()).isEqualTo("context_too_large"));
	}
}
