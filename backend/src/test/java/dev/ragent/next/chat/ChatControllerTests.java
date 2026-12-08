package dev.ragent.next.chat;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ChatControllerTests {

	private static final String HOST = "127.0.0.1:8080";
	private static final String ORIGIN = "http://127.0.0.1:8080";
	private static final String CSRF_HEADER = "X-XSRF-TOKEN";

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Test
	void streamsOrderedChunksThenDone() throws Exception {
		CsrfProof csrf = nonce();
		MvcResult result = mockMvc.perform(chatRequest(csrf, "Synthetic streaming question"))
			.andExpect(request().asyncStarted())
			.andReturn();

		result.getAsyncResult(5_000);
		String stream = mockMvc.perform(asyncDispatch(result))
			.andExpect(status().isOk())
			.andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
			.andReturn()
			.getResponse()
			.getContentAsString();

		org.assertj.core.api.Assertions.assertThat(stream)
			.contains("event:chunk")
			.contains("Fake response to: ")
			.contains("event:done")
			.doesNotContain("event:error");
		org.assertj.core.api.Assertions.assertThat(stream.indexOf("event:chunk"))
			.isLessThan(stream.indexOf("event:done"));
	}

	@Test
	void rejectsUntrustedHost() throws Exception {
		mockMvc.perform(get("/api/chat/nonce").header(HttpHeaders.HOST, "attacker.example"))
			.andExpect(status().isBadRequest())
			.andExpect(content().string(containsString("Untrusted Host")));
	}

	@Test
	void rejectsUntrustedOriginBeforeProcessingPost() throws Exception {
		CsrfProof csrf = nonce();
		mockMvc.perform(post("/api/chat")
				.header(HttpHeaders.HOST, HOST)
				.header(HttpHeaders.ORIGIN, "https://attacker.example")
				.header(CSRF_HEADER, csrf.token())
				.cookie(csrf.cookie())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"message\":\"synthetic\"}"))
			.andExpect(status().isBadRequest())
			.andExpect(content().string(containsString("Untrusted Origin")));
	}

	@Test
	void requiresOriginForPost() throws Exception {
		CsrfProof csrf = nonce();
		mockMvc.perform(post("/api/chat")
				.header(HttpHeaders.HOST, HOST)
				.header(CSRF_HEADER, csrf.token())
				.cookie(csrf.cookie())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"message\":\"synthetic\"}"))
			.andExpect(status().isBadRequest())
			.andExpect(content().string(containsString("Origin header is required")));
	}

	@Test
	void requiresNonceForPost() throws Exception {
		mockMvc.perform(post("/api/chat")
				.header(HttpHeaders.HOST, HOST)
				.header(HttpHeaders.ORIGIN, ORIGIN)
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"message\":\"synthetic\"}"))
			.andExpect(status().isForbidden());
	}

	@Test
	void rejectsUnknownRequestFields() throws Exception {
		CsrfProof csrf = nonce();
		mockMvc.perform(post("/api/chat")
				.header(HttpHeaders.HOST, HOST)
				.header(HttpHeaders.ORIGIN, ORIGIN)
				.header(CSRF_HEADER, csrf.token())
				.cookie(csrf.cookie())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"message\":\"synthetic\",\"mode\":\"live\"}"))
			.andExpect(status().isBadRequest());
	}

	@Test
	void rejectsBlankAndOversizedMessages() throws Exception {
		mockMvc.perform(chatRequest(nonce(), " "))
			.andExpect(status().isBadRequest());

		String oversized = "😀".repeat(501);
		mockMvc.perform(chatRequest(nonce(), oversized))
			.andExpect(status().isBadRequest());
	}

	@Test
	void acceptsFiveHundredUnicodeCodePoints() throws Exception {
		CsrfProof csrf = nonce();
		MvcResult result = mockMvc.perform(chatRequest(csrf, "😀".repeat(500)))
			.andExpect(request().asyncStarted())
			.andReturn();
		result.getAsyncResult(5_000);
		mockMvc.perform(asyncDispatch(result))
			.andExpect(status().isOk())
			.andExpect(content().string(containsString("event:done")));
	}

	@Test
	void emitsSecurityHeadersAndNoCorsPermission() throws Exception {
		mockMvc.perform(get("/api/chat/nonce").header(HttpHeaders.HOST, HOST))
			.andExpect(status().isOk())
			.andExpect(header().string("Content-Security-Policy", containsString("frame-ancestors 'none'")))
			.andExpect(header().string("Referrer-Policy", "no-referrer"));

		mockMvc.perform(options("/api/chat")
				.header(HttpHeaders.HOST, HOST)
				.header(HttpHeaders.ORIGIN, "https://attacker.example")
				.header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST"))
			.andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));
	}

	private CsrfProof nonce() throws Exception {
		MvcResult result = mockMvc.perform(get("/api/chat/nonce").header(HttpHeaders.HOST, HOST))
			.andExpect(status().isOk())
			.andReturn();
		String token = objectMapper.readTree(result.getResponse().getContentAsString()).path("token").asText();
		return new CsrfProof(token, result.getResponse().getCookie("XSRF-TOKEN"));
	}

	private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder chatRequest(CsrfProof csrf,
			String message) throws Exception {
		return post("/api/chat")
			.header(HttpHeaders.HOST, HOST)
			.header(HttpHeaders.ORIGIN, ORIGIN)
			.header(CSRF_HEADER, csrf.token())
			.cookie(csrf.cookie())
			.contentType(MediaType.APPLICATION_JSON)
			.content(objectMapper.writeValueAsString(new ChatRequest(message)));
	}

	private record CsrfProof(String token, Cookie cookie) {
	}

}
