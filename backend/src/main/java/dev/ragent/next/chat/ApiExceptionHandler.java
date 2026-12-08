package dev.ragent.next.chat;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class ApiExceptionHandler {

	@ExceptionHandler(ChatApiException.class)
	ProblemDetail chatError(ChatApiException exception) {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(exception.status(), exception.getMessage());
		problem.setProperty("code", exception.code());
		if (exception.runId() != null) {
			problem.setProperty("runId", exception.runId());
		}
		if (exception.runStatus() != null) {
			problem.setProperty("runStatus", exception.runStatus());
		}
		return problem;
	}

	@ExceptionHandler({ MethodArgumentNotValidException.class, HttpMessageNotReadableException.class })
	ProblemDetail invalidRequest(Exception exception) {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
				"Request must contain valid conversationId, runId, newConversation and message fields.");
		problem.setProperty("code", "invalid_request");
		return problem;
	}

}
