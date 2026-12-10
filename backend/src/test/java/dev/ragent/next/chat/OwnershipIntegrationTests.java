package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc
@DisplayName("REL-02 Two-account resource isolation")
class OwnershipIntegrationTests extends PostgresIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private PasswordEncoder passwordEncoder;

	@Test
	void isolatesConversationsRunsAndMutationsAcrossAccounts() throws Exception {
		createAccount("alice-owner", "synthetic-alice-password");
		createAccount("bob-owner", "synthetic-bob-password");
		MockHttpSession alice = ChatTestSupport.login(mockMvc, objectMapper, "alice-owner",
				"synthetic-alice-password").session();
		MockHttpSession bob = ChatTestSupport.login(mockMvc, objectMapper, "bob-owner",
				"synthetic-bob-password").session();

		ChatTestSupport.CsrfProof createCsrf = ChatTestSupport.nonce(mockMvc, objectMapper, alice);
		MvcResult created = mockMvc.perform(post("/api/conversations")
				.header(HttpHeaders.HOST, ChatTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, ChatTestSupport.ORIGIN)
				.header(ChatTestSupport.CSRF_HEADER, createCsrf.token())
				.cookie(createCsrf.cookie())
				.session(alice))
			.andExpect(status().isCreated())
			.andReturn();
		UUID conversationId = UUID.fromString(objectMapper
			.readTree(created.getResponse().getContentAsString(StandardCharsets.UTF_8))
			.path("id")
			.asText());
		UUID runId = UUID.randomUUID();

		ChatTestSupport.CsrfProof chatCsrf = ChatTestSupport.nonce(mockMvc, objectMapper, alice);
		String chatBody = objectMapper.writeValueAsString(new ChatRequest(conversationId, runId, false,
				"Synthetic private ownership question"));
		MvcResult active = mockMvc.perform(post("/api/chat")
				.header(HttpHeaders.HOST, ChatTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, ChatTestSupport.ORIGIN)
				.header(ChatTestSupport.CSRF_HEADER, chatCsrf.token())
				.cookie(chatCsrf.cookie())
				.session(alice)
				.contentType(MediaType.APPLICATION_JSON)
				.content(chatBody))
			.andExpect(request().asyncStarted())
			.andReturn();
		active.getAsyncResult(5_000);
		mockMvc.perform(asyncDispatch(active)).andExpect(status().isOk());

		mockMvc.perform(get("/api/conversations")
				.header(HttpHeaders.HOST, ChatTestSupport.HOST)
				.session(bob))
			.andExpect(status().isOk())
			.andExpect(result -> assertThat(objectMapper
				.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
				.path("total")
				.asLong()).isZero());
		mockMvc.perform(patch("/api/conversations/{id}", conversationId)
				.header(HttpHeaders.HOST, ChatTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, ChatTestSupport.ORIGIN)
				.header(ChatTestSupport.CSRF_HEADER, createCsrf.token())
				.cookie(createCsrf.cookie())
				.session(alice)
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"title\":\"Private renamed title\"}"))
			.andExpect(status().isOk())
			.andExpect(result -> assertThat(objectMapper
				.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
				.path("title")
				.asText()).isEqualTo("Private renamed title"));
		mockMvc.perform(get("/api/conversations/{id}/turns", conversationId)
				.header(HttpHeaders.HOST, ChatTestSupport.HOST)
				.session(bob))
			.andExpect(status().isNotFound());
		mockMvc.perform(get("/api/conversations/{id}/runs/{runId}", conversationId, runId)
				.header(HttpHeaders.HOST, ChatTestSupport.HOST)
				.session(bob))
			.andExpect(status().isNotFound());
		ChatTestSupport.CsrfProof bobCsrf = ChatTestSupport.nonce(mockMvc, objectMapper, bob);
		mockMvc.perform(patch("/api/conversations/{id}", conversationId)
				.header(HttpHeaders.HOST, ChatTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, ChatTestSupport.ORIGIN)
				.header(ChatTestSupport.CSRF_HEADER, bobCsrf.token())
				.cookie(bobCsrf.cookie())
				.session(bob)
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"title\":\"Cross-account rename\"}"))
			.andExpect(status().isNotFound());
		mockMvc.perform(delete("/api/conversations/{id}", conversationId)
				.header(HttpHeaders.HOST, ChatTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, ChatTestSupport.ORIGIN)
				.header(ChatTestSupport.CSRF_HEADER, bobCsrf.token())
				.cookie(bobCsrf.cookie())
				.session(bob))
			.andExpect(status().isNotFound());

		String crossChat = objectMapper.writeValueAsString(new ChatRequest(conversationId, UUID.randomUUID(),
				false, "Synthetic cross-account attempt"));
		mockMvc.perform(post("/api/chat")
				.header(HttpHeaders.HOST, ChatTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, ChatTestSupport.ORIGIN)
				.header(ChatTestSupport.CSRF_HEADER, bobCsrf.token())
				.cookie(bobCsrf.cookie())
				.session(bob)
				.contentType(MediaType.APPLICATION_JSON)
				.content(crossChat))
			.andExpect(status().isNotFound());
		mockMvc.perform(post("/api/chat/cancel")
				.header(HttpHeaders.HOST, ChatTestSupport.HOST)
				.header(HttpHeaders.ORIGIN, ChatTestSupport.ORIGIN)
				.header(ChatTestSupport.CSRF_HEADER, bobCsrf.token())
				.cookie(bobCsrf.cookie())
				.session(bob)
				.contentType(MediaType.APPLICATION_JSON)
				.content(objectMapper.writeValueAsString(new ChatCancelRequest(conversationId, runId))))
			.andExpect(status().isNotFound());
	}

	private void createAccount(String username, String password) {
		jdbc.sql("""
				insert into account (id, username, password_hash, enabled, created_at, updated_at)
				values (:id, :username, :hash, true, :now, :now)
				""")
			.param("id", UUID.randomUUID())
			.param("username", username)
			.param("hash", passwordEncoder.encode(password))
			.param("now", Timestamp.from(Instant.now()))
			.update();
	}

}
