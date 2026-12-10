package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import dev.ragent.next.identity.LoginAttemptGuard;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc
@DisplayName("REL-01 Authentication, logout, disable, reset and Session security")
class AuthIntegrationTests extends PostgresIntegrationTest {

	private static final String TEST_PASSWORD = "synthetic-test-password";

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private PasswordEncoder passwordEncoder;

	@Autowired
	private LoginAttemptGuard loginAttemptGuard;

	@Test
	void logsInReadsTheSessionAndLogsOut() throws Exception {
		ChatTestSupport.LoginResult login = ChatTestSupport.login(mockMvc, objectMapper,
				TEST_USERNAME, TEST_PASSWORD);
		assertThat(login.result().getResponse().getStatus()).isEqualTo(200);
		assertThat(login.result().getResponse().getContentAsString(StandardCharsets.UTF_8))
			.contains(TEST_USERNAME);
		assertThat(login.session()).isNotNull();

		MvcResult me = mockMvc.perform(get("/api/auth/me")
				.header(HttpHeaders.HOST, ChatTestSupport.HOST)
				.session(login.session()))
			.andExpect(status().isOk())
			.andReturn();
		assertThat(me.getResponse().getContentAsString(StandardCharsets.UTF_8)).contains(TEST_USERNAME);

		ChatTestSupport.CsrfProof csrf = ChatTestSupport.nonce(mockMvc, objectMapper, login.session());
		mockMvc.perform(post("/api/auth/logout")
				.header(HttpHeaders.HOST, ChatTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, ChatTestSupport.ORIGIN)
				.header(ChatTestSupport.CSRF_HEADER, csrf.token())
				.cookie(csrf.cookie())
				.session(login.session()))
			.andExpect(status().isNoContent());

		mockMvc.perform(get("/api/auth/me").header(HttpHeaders.HOST, ChatTestSupport.HOST))
			.andExpect(status().isUnauthorized());
	}

	@Test
	void unauthenticatedApiReturns401Problem() throws Exception {
		MvcResult result = mockMvc.perform(get("/api/conversations")
				.header(HttpHeaders.HOST, ChatTestSupport.HOST))
			.andExpect(status().isUnauthorized())
			.andReturn();
		assertThat(objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
			.path("code")
			.asText()).isEqualTo("unauthenticated");
	}

	@Test
	void wrongPasswordsAreBoundedAndEventuallyLocked() throws Exception {
		createAccount("lockuser", "synthetic-lock-password");
		for (int attempt = 0; attempt < 10; attempt++) {
			assertThat(ChatTestSupport.login(mockMvc, objectMapper, "lockuser", "wrong-password")
				.result()
				.getResponse()
				.getStatus()).isEqualTo(401);
		}
		assertThat(loginAttemptGuard.locked("lockuser")).isTrue();
		MvcResult locked = ChatTestSupport.login(mockMvc, objectMapper, "lockuser", "wrong-password").result();
		assertThat(locked.getResponse().getStatus()).isEqualTo(429);
		assertThat(objectMapper.readTree(locked.getResponse().getContentAsString(StandardCharsets.UTF_8))
			.path("code")
			.asText()).isEqualTo("login_locked");
	}

	@Test
	void successfulLoginResetsTheFailureWindow() throws Exception {
		createAccount("recover-login", "synthetic-recover-password");
		for (int attempt = 0; attempt < 9; attempt++) {
			assertThat(ChatTestSupport.login(mockMvc, objectMapper, "recover-login", "wrong-password")
				.result()
				.getResponse()
				.getStatus()).isEqualTo(401);
		}
		assertThat(ChatTestSupport.login(mockMvc, objectMapper, "recover-login",
				"synthetic-recover-password").result().getResponse().getStatus()).isEqualTo(200);

		for (int attempt = 0; attempt < 10; attempt++) {
			assertThat(ChatTestSupport.login(mockMvc, objectMapper, "recover-login", "wrong-password")
				.result()
				.getResponse()
				.getStatus()).isEqualTo(401);
		}
		assertThat(ChatTestSupport.login(mockMvc, objectMapper, "recover-login", "wrong-password")
			.result()
			.getResponse()
			.getStatus()).isEqualTo(429);
	}

	@Test
	void disablingAnAccountInvalidatesItsExistingSession() throws Exception {
		UUID accountId = createAccount("disableuser", "synthetic-disable-password");
		ChatTestSupport.LoginResult login = ChatTestSupport.login(mockMvc, objectMapper, "disableuser",
				"synthetic-disable-password");
		assertThat(login.result().getResponse().getStatus()).isEqualTo(200);

		jdbc.sql("update account set enabled = false where id = :id").param("id", accountId).update();

		MvcResult me = mockMvc.perform(get("/api/auth/me")
				.header(HttpHeaders.HOST, ChatTestSupport.HOST)
				.session(login.session()))
			.andExpect(status().isUnauthorized())
			.andReturn();
		assertThat(objectMapper.readTree(me.getResponse().getContentAsString(StandardCharsets.UTF_8))
			.path("code")
			.asText()).isEqualTo("session_invalidated");
	}

	@Test
	void resettingAPasswordInvalidatesItsExistingSession() throws Exception {
		UUID accountId = createAccount("resetuser", "synthetic-reset-password");
		ChatTestSupport.LoginResult login = ChatTestSupport.login(mockMvc, objectMapper, "resetuser",
				"synthetic-reset-password");
		assertThat(login.result().getResponse().getStatus()).isEqualTo(200);

		jdbc.sql("update account set password_hash = :hash where id = :id")
			.param("hash", passwordEncoder.encode("synthetic-new-password"))
			.param("id", accountId)
			.update();

		MvcResult me = mockMvc.perform(get("/api/auth/me")
				.header(HttpHeaders.HOST, ChatTestSupport.HOST)
				.session(login.session()))
			.andExpect(status().isUnauthorized())
			.andReturn();
		assertThat(objectMapper.readTree(me.getResponse().getContentAsString(StandardCharsets.UTF_8))
			.path("code")
			.asText()).isEqualTo("session_invalidated");
	}

	private UUID createAccount(String username, String password) {
		UUID id = UUID.randomUUID();
		jdbc.sql("""
				insert into account (id, username, password_hash, enabled, created_at, updated_at)
				values (:id, :username, :hash, true, :now, :now)
				""")
			.param("id", id)
			.param("username", username)
			.param("hash", passwordEncoder.encode(password))
			.param("now", Timestamp.from(Instant.now()))
			.update();
		return id;
	}

}
