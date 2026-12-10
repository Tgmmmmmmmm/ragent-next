package dev.ragent.next.chat;

import jakarta.validation.Valid;

import dev.ragent.next.identity.AccountPrincipal;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/chat")
public class ChatController {

	private final ChatService chatService;
	private final ChatModelClient modelClient;
	private final ChatUiProperties uiProperties;

	public ChatController(ChatService chatService, ChatModelClient modelClient, ChatUiProperties uiProperties) {
		this.chatService = chatService;
		this.modelClient = modelClient;
		this.uiProperties = uiProperties;
	}

	@GetMapping(path = "/nonce", produces = MediaType.APPLICATION_JSON_VALUE)
	ChatNonce nonce(CsrfToken token) {
		return new ChatNonce(token.getHeaderName(), token.getParameterName(), token.getToken(),
				modelClient.mode().name(), true, uiProperties.streamTimeout().toMillis(),
				modelClient.fixtures());
	}

	@PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.TEXT_EVENT_STREAM_VALUE)
	SseEmitter chat(@AuthenticationPrincipal AccountPrincipal account,
			@Valid @RequestBody ChatRequest request) {
		return chatService.start(account, request);
	}

	@PostMapping(path = "/cancel", consumes = MediaType.APPLICATION_JSON_VALUE,
			produces = MediaType.APPLICATION_JSON_VALUE)
	ChatCancelResponse cancel(@AuthenticationPrincipal AccountPrincipal account,
			@Valid @RequestBody ChatCancelRequest request) {
		return chatService.cancel(account, request);
	}

}
