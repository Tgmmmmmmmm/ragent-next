package dev.ragent.next.chat;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;

@SpringBootTest(properties = {
		"app.chat.deadline=-1ms",
		"app.chat.chunk-delay=10ms"
})
@AutoConfigureMockMvc
class ChatDeadlineTests {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Test
	void reportsExpiredDeadlineAsErrorInsteadOfDone() throws Exception {
		MvcResult nonceResult = mockMvc.perform(get("/api/chat/nonce")
				.header(HttpHeaders.HOST, "127.0.0.1:8080"))
			.andExpect(status().isOk())
			.andReturn();
		String token = objectMapper.readTree(nonceResult.getResponse().getContentAsString()).path("token").asText();
		Cookie cookie = nonceResult.getResponse().getCookie("XSRF-TOKEN");

		MvcResult result = mockMvc.perform(post("/api/chat")
				.header(HttpHeaders.HOST, "127.0.0.1:8080")
				.header(HttpHeaders.ORIGIN, "http://127.0.0.1:8080")
				.header("X-XSRF-TOKEN", token)
				.cookie(cookie)
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"message\":\"Synthetic deadline\"}"))
			.andExpect(request().asyncStarted())
			.andReturn();
		result.getAsyncResult(5_000);
		mockMvc.perform(asyncDispatch(result))
			.andExpect(status().isOk())
			.andExpect(content().string(containsString("deadline_exceeded")))
			.andExpect(content().string(not(containsString("event:done"))));
	}

}
