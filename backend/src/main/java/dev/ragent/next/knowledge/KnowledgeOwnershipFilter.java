package dev.ragent.next.knowledge;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import dev.ragent.next.lifecycle.RuntimeExecutionGuard;
import dev.ragent.next.lifecycle.RuntimeGuardUnavailableException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
final class KnowledgeOwnershipFilter extends OncePerRequestFilter {

	private final RuntimeExecutionGuard ownership;

	KnowledgeOwnershipFilter(RuntimeExecutionGuard ownership) {
		this.ownership = ownership;
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		String path = request.getRequestURI();
		return path == null || !(path.equals("/api") || path.startsWith("/api/"));
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
			FilterChain filterChain) throws ServletException, IOException {
		try (RuntimeExecutionGuard.Permit ignored = ownership.acquire()) {
			filterChain.doFilter(request, response);
		}
		catch (RuntimeGuardUnavailableException exception) {
			response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
			response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
			response.setCharacterEncoding(StandardCharsets.UTF_8.name());
			response.getWriter().write(
					"{\"title\":\"Service Unavailable\",\"status\":503,\"code\":\"runtime_unavailable\"}");
		}
	}
}
