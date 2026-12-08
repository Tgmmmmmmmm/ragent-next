package dev.ragent.next.security;

import java.io.IOException;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class LocalRequestFilter extends OncePerRequestFilter {

	private final Set<String> allowedHosts;
	private final Set<String> allowedOrigins;

	public LocalRequestFilter(LocalRequestProperties properties) {
		this.allowedHosts = properties.allowedHosts().stream()
			.map(value -> value.toLowerCase(Locale.ROOT))
			.collect(Collectors.toUnmodifiableSet());
		this.allowedOrigins = Set.copyOf(properties.allowedOrigins());
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
			throws ServletException, IOException {
		String host = request.getHeader(HttpHeaders.HOST);
		if (host == null || !allowedHosts.contains(host.toLowerCase(Locale.ROOT))) {
			reject(response, "Untrusted Host header.");
			return;
		}

		String origin = request.getHeader(HttpHeaders.ORIGIN);
		if (origin != null && !allowedOrigins.contains(origin)) {
			reject(response, "Untrusted Origin header.");
			return;
		}
		if ("POST".equalsIgnoreCase(request.getMethod())
				&& (origin == null || !allowedOrigins.contains(origin))) {
			reject(response, "Origin header is required for state-changing requests.");
			return;
		}
		filterChain.doFilter(request, response);
	}

	private void reject(HttpServletResponse response, String detail) throws IOException {
		response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
		response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
		response.getWriter().write("{\"title\":\"Bad Request\",\"detail\":\"" + detail + "\"}");
	}

}
