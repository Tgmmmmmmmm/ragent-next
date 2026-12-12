package dev.ragent.next.chat;

import java.util.UUID;

import dev.ragent.next.identity.AccountPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/conversations")
public class ConversationController {

	private final ConversationService conversations;

	public ConversationController(ConversationService conversations) {
		this.conversations = conversations;
	}

	@PostMapping
	ResponseEntity<ConversationView> create(@AuthenticationPrincipal AccountPrincipal account,
			@RequestBody(required = false) ConversationCreateRequest request) {
		return ResponseEntity.status(HttpStatus.CREATED)
			.body(conversations.create(account.id(), request));
	}

	@GetMapping
	PageResult<ConversationView> list(@AuthenticationPrincipal AccountPrincipal account,
			@RequestParam(defaultValue = "0") int page,
			@RequestParam(defaultValue = "20") int size) {
		return conversations.list(account.id(), page, size);
	}

	@GetMapping("/{conversationId}/turns")
	PageResult<TurnView> turns(@AuthenticationPrincipal AccountPrincipal account,
			@PathVariable UUID conversationId,
			@RequestParam(defaultValue = "0") int page,
			@RequestParam(defaultValue = "20") int size) {
		return conversations.turns(account.id(), conversationId, page, size);
	}

	@GetMapping("/{conversationId}/runs/{runId}")
	RunView run(@AuthenticationPrincipal AccountPrincipal account,
			@PathVariable UUID conversationId, @PathVariable UUID runId) {
		return conversations.run(account.id(), conversationId, runId);
	}

	@DeleteMapping("/{conversationId}")
	ResponseEntity<Void> delete(@AuthenticationPrincipal AccountPrincipal account,
			@PathVariable UUID conversationId) {
		conversations.delete(account.id(), conversationId);
		return ResponseEntity.noContent().build();
	}

	@PatchMapping("/{conversationId}")
	ConversationView rename(@AuthenticationPrincipal AccountPrincipal account,
			@PathVariable UUID conversationId,
			@jakarta.validation.Valid @RequestBody ConversationRenameRequest request) {
		return conversations.rename(account.id(), conversationId, request.title());
	}

}
