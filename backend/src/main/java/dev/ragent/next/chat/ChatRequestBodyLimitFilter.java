package dev.ragent.next.chat;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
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

	static final int MAX_REQUEST_BODY_BYTES = 128 * 1024;

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
			throws ServletException, IOException {
		// MVC may match decoded or normalized paths differently from getRequestURI().
		// Apply the same bounded read to every body-bearing request before route selection.
		if (!"POST".equalsIgnoreCase(request.getMethod())
				&& !"PUT".equalsIgnoreCase(request.getMethod())
				&& !"PATCH".equalsIgnoreCase(request.getMethod())) {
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
		private Map<String, String[]> parameters;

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

		@Override
		public String getParameter(String name) {
			String[] values = parameterMap().get(name);
			return values == null || values.length == 0 ? null : values[0];
		}

		@Override
		public Map<String, String[]> getParameterMap() {
			return parameterMap();
		}

		@Override
		public java.util.Enumeration<String> getParameterNames() {
			return Collections.enumeration(parameterMap().keySet());
		}

		@Override
		public String[] getParameterValues(String name) {
			String[] values = parameterMap().get(name);
			return values == null ? null : values.clone();
		}

		private Map<String, String[]> parameterMap() {
			if (parameters != null) {
				return parameters;
			}
			Map<String, java.util.List<String>> collected = new LinkedHashMap<>();
			ServletRequest original = getRequest();
			if (original.getParameterMap() != null) {
				original.getParameterMap().forEach((key, values) -> {
					for (String value : values) {
						collected.computeIfAbsent(key, ignored -> new java.util.ArrayList<>()).add(value);
					}
				});
			}
			String contentType = getContentType();
			if (contentType == null
					|| !contentType.toLowerCase(java.util.Locale.ROOT)
						.startsWith(MediaType.APPLICATION_FORM_URLENCODED_VALUE)) {
				parameters = Collections.unmodifiableMap(simpleMap(collected));
				return parameters;
			}
			Charset charset = getCharacterEncoding() == null ? StandardCharsets.UTF_8
					: Charset.forName(getCharacterEncoding());
			String form = new String(body, charset);
			for (String pair : form.split("&")) {
				if (pair.isEmpty()) {
					continue;
				}
				int separator = pair.indexOf('=');
				String key = separator < 0 ? pair : pair.substring(0, separator);
				String value = separator < 0 ? "" : pair.substring(separator + 1);
				collected.computeIfAbsent(URLDecoder.decode(key, charset), ignored -> new java.util.ArrayList<>())
					.add(URLDecoder.decode(value, charset));
			}
			parameters = Collections.unmodifiableMap(simpleMap(collected));
			return parameters;
		}

		private static Map<String, String[]> simpleMap(
				Map<String, java.util.List<String>> collected) {
			Map<String, String[]> result = new LinkedHashMap<>();
			collected.forEach((key, values) -> result.put(key, values.toArray(String[]::new)));
			return result;
		}

	}

}
