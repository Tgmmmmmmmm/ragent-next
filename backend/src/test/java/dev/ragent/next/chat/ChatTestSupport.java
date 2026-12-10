package dev.ragent.next.chat;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import jakarta.servlet.http.Cookie;

import dev.ragent.next.identity.AccountPrincipal;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class ChatTestSupport {

	static final String HOST = "127.0.0.1:8080";
	static final String ORIGIN = "http://127.0.0.1:8080";
	static final String CSRF_HEADER = "X-XSRF-TOKEN";

	private ChatTestSupport() {
	}

	static RequestPostProcessor account() {
		AccountPrincipal principal = new AccountPrincipal(PostgresIntegrationTest.TEST_ACCOUNT_ID,
				PostgresIntegrationTest.TEST_USERNAME, PostgresIntegrationTest.TEST_PASSWORD_HASH, true, 0);
		return SecurityMockMvcRequestPostProcessors.authentication(
				new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
	}

	static CsrfProof nonce(MockMvc mockMvc, ObjectMapper objectMapper) throws Exception {
		return nonce(mockMvc, objectMapper, null);
	}

	static CsrfProof nonce(MockMvc mockMvc, ObjectMapper objectMapper, MockHttpSession session) throws Exception {
		var request = get("/api/chat/nonce").header(HttpHeaders.HOST, HOST);
		if (session != null) {
			request.session(session);
		}
		MvcResult result = mockMvc.perform(request)
			.andExpect(status().isOk())
			.andReturn();
		JsonNode body = objectMapper.readTree(
				result.getResponse().getContentAsString(StandardCharsets.UTF_8));
		String token = body.path("token").asText();
		String mode = body.path("mode").asText();
		return new CsrfProof(token, result.getResponse().getCookie("XSRF-TOKEN"), mode);
	}

	static LoginResult login(MockMvc mockMvc, ObjectMapper objectMapper, String username, String password)
			throws Exception {
		CsrfProof csrf = nonce(mockMvc, objectMapper);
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

	static MockHttpServletRequestBuilder chatRequest(MockMvc mockMvc, ObjectMapper objectMapper, CsrfProof csrf,
			UUID conversationId, UUID runId, boolean newConversation, String message) throws Exception {
		return chatRequest(csrf, conversationId, runId, newConversation, message, objectMapper);
	}

	static MockHttpServletRequestBuilder chatRequest(CsrfProof csrf, UUID conversationId, UUID runId,
			boolean newConversation, String message, ObjectMapper objectMapper) throws Exception {
		return chatRequest("/api/chat", csrf, conversationId, runId, newConversation, message, objectMapper);
	}

	static MockHttpServletRequestBuilder chatRequest(String path, CsrfProof csrf, UUID conversationId, UUID runId,
			boolean newConversation, String message, ObjectMapper objectMapper) throws Exception {
		return chatRequest(path, csrf, confirmedRequest(csrf, conversationId, runId, newConversation,
				message, null),
				objectMapper);
	}

	private static ChatRequest confirmedRequest(CsrfProof csrf, UUID conversationId, UUID runId,
			boolean newConversation, String message, String fixtureId) {
		return new ChatRequest(conversationId, runId, newConversation, message, fixtureId,
				csrf.mode(), "LIVE".equals(csrf.mode()));
	}

	static MockHttpServletRequestBuilder chatRequest(String path, CsrfProof csrf, ChatRequest request,
			ObjectMapper objectMapper) throws Exception {
		return post(path)
			.header(HttpHeaders.HOST, HOST)
			.header(HttpHeaders.ORIGIN, ORIGIN)
			.header(CSRF_HEADER, csrf.token())
			.cookie(csrf.cookie())
			.with(account())
			.contentType(MediaType.APPLICATION_JSON)
			.content(objectMapper.writeValueAsString(request));
	}

	static StreamResult stream(MockMvc mockMvc, ObjectMapper objectMapper, CsrfProof csrf,
			UUID conversationId, UUID runId, boolean newConversation, String message) throws Exception {
		return stream(mockMvc, objectMapper, csrf, conversationId, runId, newConversation, message, null);
	}

	static StreamResult stream(MockMvc mockMvc, ObjectMapper objectMapper, CsrfProof csrf,
			UUID conversationId, UUID runId, boolean newConversation, String message, String fixtureId)
			throws Exception {
		MvcResult result = mockMvc
			.perform(chatRequest("/api/chat", csrf,
					confirmedRequest(csrf, conversationId, runId, newConversation, message, fixtureId),
					objectMapper))
			.andExpect(request().asyncStarted())
			.andReturn();
		result.getAsyncResult(5_000);
		MvcResult dispatched = mockMvc.perform(asyncDispatch(result))
			.andExpect(status().isOk())
			.andReturn();
		return new StreamResult(dispatched.getResponse().getContentAsString(StandardCharsets.UTF_8),
				dispatched.getResponse().getContentAsByteArray());
	}

	static CancelResult cancel(MockMvc mockMvc, ObjectMapper objectMapper, CsrfProof csrf,
			UUID conversationId, UUID runId) throws Exception {
		MvcResult result = mockMvc.perform(cancelRequest(csrf, conversationId, runId, objectMapper))
			.andExpect(status().isOk())
			.andReturn();
		String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
		return new CancelResult(objectMapper.readTree(body), body);
	}

	static MockHttpServletRequestBuilder cancelRequest(CsrfProof csrf, UUID conversationId, UUID runId,
			ObjectMapper objectMapper) throws Exception {
		return post("/api/chat/cancel")
			.header(HttpHeaders.HOST, HOST)
			.header(HttpHeaders.ORIGIN, ORIGIN)
			.header(CSRF_HEADER, csrf.token())
			.cookie(csrf.cookie())
			.with(account())
			.contentType(MediaType.APPLICATION_JSON)
			.content(objectMapper.writeValueAsString(new ChatCancelRequest(conversationId, runId)));
	}

	static List<Event> events(String stream, ObjectMapper objectMapper) {
		String normalized = stream.replace("\r\n", "\n").replace('\r', '\n');
		List<Event> events = new ArrayList<>();
		for (String frame : normalized.split("\n\n")) {
			if (frame.isBlank()) {
				continue;
			}
			String name = "message";
			List<String> data = new ArrayList<>();
			for (String line : frame.split("\n")) {
				if (line.startsWith("event:")) {
					name = line.substring("event:".length()).strip();
				}
				else if (line.startsWith("data:")) {
					data.add(line.substring("data:".length()).stripLeading());
				}
			}
			if (!data.isEmpty()) {
				events.add(new Event(name, objectMapper.readTree(String.join("\n", data))));
			}
		}
		return events;
	}

	static String streamText(List<Event> events) {
		return events.stream()
			.filter(event -> event.name().equals("chunk"))
			.map(event -> event.data().path("text").asText())
			.reduce("", String::concat);
	}

	static void await(BooleanSupplier condition) throws InterruptedException {
		long deadline = System.nanoTime() + 2_000_000_000L;
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() >= deadline) {
				throw new AssertionError("Condition was not met within two seconds");
			}
			Thread.sleep(10);
		}
	}

	static <T> T completeWithin(Future<T> future, long timeoutMillis, String operation) throws Exception {
		try {
			return future.get(timeoutMillis, TimeUnit.MILLISECONDS);
		}
		catch (TimeoutException exception) {
			throw new AssertionError(operation + " did not complete within " + timeoutMillis + " ms\n"
					+ threadDump(), exception);
		}
	}

	private static String threadDump() {
		return Thread.getAllStackTraces()
			.entrySet()
			.stream()
			.sorted((left, right) -> left.getKey().getName().compareTo(right.getKey().getName()))
			.map(entry -> {
				Thread thread = entry.getKey();
				StringBuilder dump = new StringBuilder("\"" + thread.getName() + "\" ")
					.append(thread.getState());
				if (thread.isDaemon()) {
					dump.append(" daemon");
				}
				dump.append('\n');
				for (StackTraceElement frame : entry.getValue()) {
					dump.append("\tat ").append(frame).append('\n');
				}
				return dump.toString();
			})
			.collect(Collectors.joining());
	}

	record CsrfProof(String token, Cookie cookie, String mode) {
	}

	record LoginResult(MvcResult result, MockHttpSession session) {
	}

	record StreamResult(String body, byte[] bytes) {
	}

	record CancelResult(JsonNode data, String body) {
	}

	record Event(String name, JsonNode data) {
	}

}
