package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class ChatRequestBodyLimitFilterTests {

	private final ChatRequestBodyLimitFilter filter = new ChatRequestBodyLimitFilter();

	@Test
	void rejectsKnownOversizedContentBeforeTheController() throws Exception {
		byte[] body = "x".repeat(ChatRequestBodyLimitFilter.MAX_REQUEST_BODY_BYTES + 1)
			.getBytes(StandardCharsets.UTF_8);
		MockHttpServletRequest request = request(body);
		MockHttpServletResponse response = new MockHttpServletResponse();
		MockFilterChain chain = new MockFilterChain();

		filter.doFilter(request, response, chain);

		assertThat(response.getStatus()).isEqualTo(413);
		assertThat(response.getContentType()).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
		assertThat(chain.getRequest()).isNull();
	}

	@Test
	void rejectsChunkedBodyWithoutContentLengthAtTheBoundary() throws Exception {
		byte[] body = "x".repeat(ChatRequestBodyLimitFilter.MAX_REQUEST_BODY_BYTES + 1)
			.getBytes(StandardCharsets.UTF_8);
		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/chat") {

			@Override
			public int getContentLength() {
				return -1;
			}

			@Override
			public long getContentLengthLong() {
				return -1;
			}
		};
		request.setContent(body);
		request.addHeader("Transfer-Encoding", "chunked");
		MockHttpServletResponse response = new MockHttpServletResponse();
		MockFilterChain chain = new MockFilterChain();

		filter.doFilter(request, response, chain);

		assertThat(response.getStatus()).isEqualTo(413);
		assertThat(chain.getRequest()).isNull();
	}

	@Test
	void passesABoundedBodyToTheControllerAndDoesNotLimitOtherPaths() throws Exception {
		byte[] body = "{\"message\":\"synthetic\"}".getBytes(StandardCharsets.UTF_8);
		MockHttpServletRequest request = request(body);
		MockHttpServletResponse response = new MockHttpServletResponse();
		MockFilterChain chain = new MockFilterChain();

		filter.doFilter(request, response, chain);

		assertThat(response.getStatus()).isEqualTo(200);
		assertThat(chain.getRequest()).isNotNull();
		assertThat(chain.getRequest().getInputStream().readAllBytes()).isEqualTo(body);

		MockHttpServletRequest nonce = new MockHttpServletRequest("GET", "/api/chat/nonce");
		MockFilterChain nonceChain = new MockFilterChain();
		filter.doFilter(nonce, new MockHttpServletResponse(), nonceChain);
		assertThat(nonceChain.getRequest()).isNotNull();
	}

	private MockHttpServletRequest request(byte[] body) {
		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/chat");
		request.setContent(body);
		return request;
	}

}
