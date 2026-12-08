package dev.ragent.next.chat;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {
		"app.chat.max-concurrent=1",
		"app.chat.chunk-delay=1s"
})
@AutoConfigureMockMvc
class ChatConcurrencyTests {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Test
	void rejectsAStreamBeyondTheConcurrencyLimit() throws Exception {
		CsrfProof first = nonce();
		MvcResult active = mockMvc.perform(chatRequest(first, "Synthetic active stream"))
			.andExpect(request().asyncStarted())
			.andReturn();

		CsrfProof second = nonce();
		mockMvc.perform(chatRequest(second, "Synthetic rejected stream"))
			.andExpect(status().isTooManyRequests());

		active.getAsyncResult(5_000);
		mockMvc.perform(asyncDispatch(active)).andExpect(status().isOk());
	}

	private CsrfProof nonce() throws Exception {
		MvcResult result = mockMvc.perform(get("/api/chat/nonce")
				.header(HttpHeaders.HOST, "127.0.0.1:8080"))
			.andExpect(status().isOk())
			.andReturn();
		String token = objectMapper.readTree(result.getResponse().getContentAsString()).path("token").asText();
		return new CsrfProof(token, result.getResponse().getCookie("XSRF-TOKEN"));
	}

	private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder chatRequest(CsrfProof csrf,
			String message) throws Exception {
		return post("/api/chat")
			.header(HttpHeaders.HOST, "127.0.0.1:8080")
			.header(HttpHeaders.ORIGIN, "http://127.0.0.1:8080")
			.header("X-XSRF-TOKEN", csrf.token())
			.cookie(csrf.cookie())
			.contentType(MediaType.APPLICATION_JSON)
			.content(objectMapper.writeValueAsString(new ChatRequest(message)));
	}

	private record CsrfProof(String token, Cookie cookie) {
	}

}
