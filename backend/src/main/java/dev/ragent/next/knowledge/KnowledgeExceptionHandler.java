package dev.ragent.next.knowledge;

import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class KnowledgeExceptionHandler {

	@ExceptionHandler(KnowledgeApiException.class)
	ProblemDetail knowledgeError(KnowledgeApiException exception) {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(exception.status(),
				exception.getMessage());
		problem.setProperty("code", exception.code());
		return problem;
	}

}
