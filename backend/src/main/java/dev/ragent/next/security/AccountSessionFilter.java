package dev.ragent.next.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Optional;

import dev.ragent.next.identity.AccountPrincipal;
import dev.ragent.next.identity.AccountRecord;
import dev.ragent.next.identity.AccountRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

final class AccountSessionFilter extends OncePerRequestFilter {

	private final AccountRepository accounts;
	private final ObjectMapper objectMapper;

	AccountSessionFilter(AccountRepository accounts, ObjectMapper objectMapper) {
		this.accounts = accounts;
		this.objectMapper = objectMapper;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
			FilterChain filterChain) throws ServletException, IOException {
		Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
		if (request.getRequestURI().startsWith("/api/") && authentication != null
				&& authentication.getPrincipal() instanceof AccountPrincipal principal) {
			Optional<AccountRecord> current = accounts.findById(principal.id());
			if (current.isEmpty() || !current.get().enabled()
					|| current.get().sessionVersion() != principal.sessionVersion()
					|| !MessageDigest.isEqual(current.get().passwordHash().getBytes(StandardCharsets.UTF_8),
							principal.getPassword().getBytes(StandardCharsets.UTF_8))) {
				SecurityContextHolder.clearContext();
				if (request.getSession(false) != null) {
					request.getSession(false).invalidate();
				}
				SecurityProblems.write(response, objectMapper, HttpStatus.UNAUTHORIZED,
						"session_invalidated", "The local session is no longer valid.");
				return;
			}
		}
		filterChain.doFilter(request, response);
	}

}
