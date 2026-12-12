package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import jakarta.servlet.http.HttpServletRequest;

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
		MockHttpServletRequest request = request("/api/chat", body);
		MockHttpServletResponse response = new MockHttpServletResponse();
		MockFilterChain chain = new MockFilterChain();

		filter.doFilter(request, response, chain);

		assertThat(response.getStatus()).isEqualTo(413);
		assertThat(response.getContentType()).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
		assertThat(chain.getRequest()).isNull();
	}

	@Test
	void rejectsAnOversizedEncodedPathAliasWithoutUriMatching() throws Exception {
		byte[] body = "x".repeat(ChatRequestBodyLimitFilter.MAX_REQUEST_BODY_BYTES + 1)
			.getBytes(StandardCharsets.UTF_8);
		MockHttpServletRequest request = request("/api/%63hat", body);
		MockHttpServletResponse response = new MockHttpServletResponse();
		MockFilterChain chain = new MockFilterChain();

		filter.doFilter(request, response, chain);

		assertThat(response.getStatus()).isEqualTo(413);
		assertThat(chain.getRequest()).isNull();
	}

	@Test
	void rejectsChunkedBodyWithoutContentLengthAtTheBoundary() throws Exception {
		byte[] body = "x".repeat(ChatRequestBodyLimitFilter.MAX_REQUEST_BODY_BYTES + 1)
			.getBytes(StandardCharsets.UTF_8);
		MockHttpServletRequest request = chunkedRequest("/api/chat", body);
		MockHttpServletResponse response = new MockHttpServletResponse();
		MockFilterChain chain = new MockFilterChain();

		filter.doFilter(request, response, chain);

		assertThat(response.getStatus()).isEqualTo(413);
		assertThat(chain.getRequest()).isNull();
	}

	@Test
	void passesTheExactBoundaryForKnownAndChunkedLengths() throws Exception {
		byte[] body = "x".repeat(ChatRequestBodyLimitFilter.MAX_REQUEST_BODY_BYTES)
			.getBytes(StandardCharsets.UTF_8);
		MockHttpServletRequest knownLength = request("/api/chat", body);
		MockHttpServletResponse response = new MockHttpServletResponse();
		MockFilterChain chain = new MockFilterChain();

		filter.doFilter(knownLength, response, chain);

		assertThat(response.getStatus()).isEqualTo(200);
		assertThat(chain.getRequest()).isNotNull();
		assertThat(chain.getRequest().getInputStream().readAllBytes()).isEqualTo(body);

		MockHttpServletRequest chunked = chunkedRequest("/api/chat", body);
		MockFilterChain chunkedChain = new MockFilterChain();
		filter.doFilter(chunked, new MockHttpServletResponse(), chunkedChain);
		assertThat(chunkedChain.getRequest()).isNotNull();
		assertThat(chunkedChain.getRequest().getInputStream().readAllBytes()).isEqualTo(body);
	}

	@Test
	void rejectsOversizedBodyBearingRequestsBeforeTheController() throws Exception {
		byte[] body = "x".repeat(ChatRequestBodyLimitFilter.MAX_REQUEST_BODY_BYTES + 1)
			.getBytes(StandardCharsets.UTF_8);
		for (String method : new String[] { "PUT", "PATCH" }) {
			MockHttpServletRequest request = request(method, "/api/knowledge-bases/1", body);
			MockHttpServletResponse response = new MockHttpServletResponse();
			MockFilterChain chain = new MockFilterChain();

			filter.doFilter(request, response, chain);

			assertThat(response.getStatus()).isEqualTo(413);
			assertThat(chain.getRequest()).isNull();
		}
	}

	@Test
	void doesNotApplyTheBodyLimitToOtherMethods() throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/chat") {

			@Override
			public int getContentLength() {
				return ChatRequestBodyLimitFilter.MAX_REQUEST_BODY_BYTES + 1;
			}
		};
		MockFilterChain chain = new MockFilterChain();

		filter.doFilter(request, new MockHttpServletResponse(), chain);

		assertThat(chain.getRequest()).isNotNull();
	}

	@Test
	void preservesQueryMetadataForRawNonFormPosts() throws Exception {
		byte[] body = "synthetic knowledge document".getBytes(StandardCharsets.UTF_8);
		MockHttpServletRequest request = request(
				"/api/knowledge-bases/00000000-0000-4000-8000-000000000001/documents", body);
		request.setContentType("text/markdown");
		request.addParameter("filename", "manual.md");
		MockFilterChain chain = new MockFilterChain();

		filter.doFilter(request, new MockHttpServletResponse(), chain);

		HttpServletRequest wrapped = (HttpServletRequest) chain.getRequest();
		assertThat(wrapped).isNotNull();
		assertThat(wrapped.getParameter("filename")).isEqualTo("manual.md");
		assertThat(wrapped.getInputStream().readAllBytes()).isEqualTo(body);
	}

	private MockHttpServletRequest request(String path, byte[] body) {
		return request("POST", path, body);
	}

	private MockHttpServletRequest request(String method, String path, byte[] body) {
		MockHttpServletRequest request = new MockHttpServletRequest(method, path);
		request.setContent(body);
		return request;
	}

	private MockHttpServletRequest chunkedRequest(String path, byte[] body) {
		MockHttpServletRequest request = new MockHttpServletRequest("POST", path) {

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
		return request;
	}

}
