package dev.ragent.next.chat;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class ChatRequestBodyLimitFilter extends OncePerRequestFilter {

	static final int MAX_REQUEST_BODY_BYTES = 16 * 1024;

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
			throws ServletException, IOException {
		// MVC may match decoded or normalized paths differently from getRequestURI().
		// Apply the same bounded read to every POST before route selection.
		if (!"POST".equalsIgnoreCase(request.getMethod())) {
			filterChain.doFilter(request, response);
			return;
		}
		if (request.getContentLengthLong() > MAX_REQUEST_BODY_BYTES) {
			reject(response);
			return;
		}

		byte[] body = request.getInputStream().readNBytes(MAX_REQUEST_BODY_BYTES + 1);
		if (body.length > MAX_REQUEST_BODY_BYTES) {
			reject(response);
			return;
		}
		filterChain.doFilter(new LimitedBodyRequest(request, body), response);
	}

	private void reject(HttpServletResponse response) throws IOException {
		response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
		response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
		response.setCharacterEncoding(StandardCharsets.UTF_8.name());
		response.getWriter().write(
				"{\"title\":\"Payload Too Large\",\"status\":413,\"code\":\"request_too_large\"}");
	}

	private static final class LimitedBodyRequest extends HttpServletRequestWrapper {

		private final byte[] body;

		private LimitedBodyRequest(HttpServletRequest request, byte[] body) {
			super(request);
			this.body = body;
		}

		@Override
		public ServletInputStream getInputStream() {
			ByteArrayInputStream input = new ByteArrayInputStream(body);
			return new ServletInputStream() {

				@Override
				public boolean isFinished() {
					return input.available() == 0;
				}

				@Override
				public boolean isReady() {
					return true;
				}

				@Override
				public void setReadListener(ReadListener readListener) {
					throw new UnsupportedOperationException("Asynchronous body reads are not supported");
				}

				@Override
				public int read() {
					return input.read();
				}

				@Override
				public int read(byte[] bytes, int offset, int length) {
					return input.read(bytes, offset, length);
				}
			};
		}

		@Override
		public BufferedReader getReader() {
			Charset charset = getCharacterEncoding() == null ? StandardCharsets.UTF_8
					: Charset.forName(getCharacterEncoding());
			return new BufferedReader(new InputStreamReader(getInputStream(), charset));
		}

		@Override
		public int getContentLength() {
			return body.length;
		}

		@Override
		public long getContentLengthLong() {
			return body.length;
		}

	}

}
