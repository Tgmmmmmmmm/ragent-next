package dev.ragent.next.knowledge;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;

import jakarta.servlet.http.Cookie;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

final class KnowledgeTestSupport {

	static final String HOST = "127.0.0.1:8080";
	static final String ORIGIN = "http://127.0.0.1:8080";
	static final String CSRF_HEADER = "X-XSRF-TOKEN";

	private KnowledgeTestSupport() {
	}

	static CsrfProof nonce(MockMvc mockMvc, ObjectMapper objectMapper,
			MockHttpSession session) throws Exception {
		var request = get("/api/chat/nonce").header(HttpHeaders.HOST, HOST);
		if (session != null) {
			request.session(session);
		}
		MvcResult result = mockMvc.perform(request)
			.andExpect(status().isOk())
			.andReturn();
		String token = objectMapper
			.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
			.path("token")
			.asText();
		return new CsrfProof(token, result.getResponse().getCookie("XSRF-TOKEN"));
	}

	static LoginResult login(MockMvc mockMvc, ObjectMapper objectMapper, String username,
			String password) throws Exception {
		CsrfProof csrf = nonce(mockMvc, objectMapper, null);
		MvcResult result = mockMvc.perform(post("/api/auth/login")
				.header(HttpHeaders.HOST, HOST)
				.header(HttpHeaders.ORIGIN, ORIGIN)
				.header(CSRF_HEADER, csrf.token())
				.cookie(csrf.cookie())
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.param("username", username)
				.param("password", password))
			.andReturn();
		return new LoginResult(result, (MockHttpSession) result.getRequest().getSession(false));
	}

	record CsrfProof(String token, Cookie cookie) {
	}

	record LoginResult(MvcResult result, MockHttpSession session) {
	}

}
