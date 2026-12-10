package dev.ragent.next.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import dev.ragent.next.identity.AccountRepository;
import dev.ragent.next.identity.LoginAttemptGuard;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class SecurityConfiguration {

	@Bean
	SecurityFilterChain localSecurityFilterChain(HttpSecurity http, ObjectMapper objectMapper,
			LoginAttemptGuard loginAttemptGuard, AccountRepository accounts) throws Exception {
		CsrfTokenRequestAttributeHandler csrfRequestHandler = new CsrfTokenRequestAttributeHandler();
		http
			.authorizeHttpRequests(requests -> requests
				.requestMatchers("/api/auth/login", "/api/auth/me", "/api/chat/nonce", "/error").permitAll()
				.requestMatchers("/api/**").authenticated()
				.anyRequest().permitAll())
			.csrf(csrf -> csrf
				.csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
				.csrfTokenRequestHandler(csrfRequestHandler))
			.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
			.requestCache(AbstractHttpConfigurer::disable)
			.formLogin(form -> form
				.loginProcessingUrl("/api/auth/login")
				.successHandler((request, response, authentication) -> {
					loginAttemptGuard.recordSuccess(authentication.getName());
					response.setStatus(HttpStatus.OK.value());
					response.setContentType(MediaType.APPLICATION_JSON_VALUE);
					objectMapper.writeValue(response.getOutputStream(),
							java.util.Map.of("username", authentication.getName()));
				})
				.failureHandler((request, response, exception) -> {
					String username = request.getParameter("username");
					if (username != null && !username.isBlank()) {
						loginAttemptGuard.recordFailure(username.strip().toLowerCase(java.util.Locale.ROOT));
					}
					problem(response, objectMapper, HttpStatus.UNAUTHORIZED, "invalid_credentials",
							"The username or password is invalid.");
				})
				.permitAll())
			.httpBasic(AbstractHttpConfigurer::disable)
			.logout(logout -> logout
				.logoutUrl("/api/auth/logout")
				.invalidateHttpSession(true)
				.deleteCookies("JSESSIONID")
				.logoutSuccessHandler((request, response, authentication) -> response.setStatus(HttpStatus.NO_CONTENT.value())))
			.exceptionHandling(exceptions -> exceptions
				.authenticationEntryPoint((request, response, exception) -> SecurityProblems.write(response,
						objectMapper, HttpStatus.UNAUTHORIZED, "unauthenticated",
						"Authentication is required.")))
			.addFilterBefore(new LoginAttemptFilter(loginAttemptGuard, objectMapper),
					UsernamePasswordAuthenticationFilter.class)
			.addFilterBefore(new AccountSessionFilter(accounts, objectMapper), AuthorizationFilter.class)
			.headers(headers -> headers
				.contentSecurityPolicy(csp -> csp.policyDirectives(
						"default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; "
								+ "connect-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'"))
				.referrerPolicy(referrer -> referrer.policy(
						org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER))
				.frameOptions(frame -> frame.deny()));
		return http.build();
	}

	private static void problem(HttpServletResponse response, ObjectMapper objectMapper, HttpStatus status,
			String code, String detail) throws IOException {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
		problem.setProperty("code", code);
		response.setStatus(status.value());
		response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
		response.setCharacterEncoding(StandardCharsets.UTF_8.name());
		objectMapper.writeValue(response.getOutputStream(), problem);
	}

	private static final class LoginAttemptFilter extends OncePerRequestFilter {

		private final LoginAttemptGuard guard;
		private final ObjectMapper objectMapper;

		private LoginAttemptFilter(LoginAttemptGuard guard, ObjectMapper objectMapper) {
			this.guard = guard;
			this.objectMapper = objectMapper;
		}

		@Override
		protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
				FilterChain filterChain) throws ServletException, IOException {
			if ("POST".equalsIgnoreCase(request.getMethod())
					&& "/api/auth/login".equals(request.getRequestURI())) {
				String username = request.getParameter("username");
				if (username != null
						&& guard.locked(username.strip().toLowerCase(java.util.Locale.ROOT))) {
					problem(response, objectMapper, HttpStatus.TOO_MANY_REQUESTS, "login_locked",
							"Too many failed login attempts. Try again later.");
					return;
				}
			}
			filterChain.doFilter(request, response);
		}

	}

}
