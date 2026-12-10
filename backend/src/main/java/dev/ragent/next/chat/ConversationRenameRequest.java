package dev.ragent.next.chat;

import jakarta.validation.constraints.NotBlank;

public record ConversationRenameRequest(@NotBlank String title) {
}
