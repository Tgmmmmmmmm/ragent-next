package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.util.StringUtils;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {
		"app.chat.deadline=10s",
		"app.chat.chunk-delay=0ms",
		"app.chat.chunk-code-points=128"
})
@AutoConfigureMockMvc
@Import(ChatDeadlineBoundaryTests.SteppingClockConfiguration.class)
class ChatDeadlineBoundaryTests {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Test
	void reportsDeadlineCrossedAfterTheOnlyChunkWithoutSendingDone() throws Exception {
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
				.content("{\"message\":\"x\"}"))
			.andExpect(request().asyncStarted())
			.andReturn();
		result.getAsyncResult(5_000);

		String stream = mockMvc.perform(asyncDispatch(result))
			.andExpect(status().isOk())
			.andReturn()
			.getResponse()
			.getContentAsString();

		assertThat(StringUtils.countOccurrencesOf(stream, "event:chunk")).isEqualTo(1);
		assertThat(stream)
			.contains("deadline_exceeded")
			.doesNotContain("event:done");
	}

	@TestConfiguration
	static class SteppingClockConfiguration {

		@Bean
		@Primary
		Clock steppingClock() {
			return new SteppingClock();
		}

	}

	static final class SteppingClock extends Clock {

		private static final Instant START = Instant.parse("2026-12-08T00:00:00Z");

		private final AtomicInteger calls = new AtomicInteger();

		@Override
		public ZoneOffset getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(java.time.ZoneId zone) {
			return this;
		}

		@Override
		public Instant instant() {
			return calls.getAndIncrement() < 2 ? START : START.plusSeconds(11);
		}

	}

}
