package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import dev.ragent.next.RagentNextApplication;
import dev.ragent.next.identity.AccountPrincipal;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(properties = "app.runtime.instance-lock-check-interval=100ms")
@ActiveProfiles("single-instance-test")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SingleInstanceGuardTests extends PostgresIntegrationTest {

	@Autowired
	private SingleInstanceGuard guard;

	@Autowired
	private ChatService chatService;

	@Autowired
	private Environment environment;

	@Test
	@Order(1)
	void rejectsASecondWebRuntimeBeforeItCanMigrateOrRecover() {
		assertThat(guard.isReady()).isTrue();

		assertThatThrownBy(() -> new SpringApplicationBuilder(RagentNextApplication.class)
			.web(WebApplicationType.SERVLET)
			.run("--server.port=0",
					"--spring.profiles.active=single-instance-test",
					"--spring.datasource.url="
							+ environment.getRequiredProperty("spring.datasource.url"),
					"--spring.datasource.username="
							+ environment.getRequiredProperty("spring.datasource.username"),
					"--spring.datasource.password="
							+ environment.getRequiredProperty("spring.datasource.password")))
			.hasRootCauseInstanceOf(IllegalStateException.class)
			.hasStackTraceContaining("already owns the database runtime lock");
		assertThat(guard.isReady()).isTrue();
	}

	@Test
	@Order(2)
	void lockLossStopsNewDispatchAndMarksTheRuntimeUnavailable() throws Exception {
		Integer lockPid = jdbc.sql("""
				select pid
				from pg_locks
				where locktype = 'advisory'
					and granted
					and pid <> pg_backend_pid()
				order by pid
				limit 1
				""")
			.query(Integer.class)
			.single();
		assertThat(jdbc.sql("select pg_terminate_backend(:pid)")
			.param("pid", lockPid)
			.query(Boolean.class)
			.single()).isTrue();
		guard.verifyLock();
		assertThat(guard.isReady()).isFalse();

		AccountPrincipal account = new AccountPrincipal(TEST_ACCOUNT_ID, TEST_USERNAME,
				TEST_PASSWORD_HASH, true, 0);
		assertThatThrownBy(() -> chatService.start(account,
				new ChatRequest(UUID.randomUUID(), UUID.randomUUID(), true, "Synthetic lock loss")))
			.isInstanceOfSatisfying(ChatApiException.class, exception -> {
				assertThat(exception.status().value()).isEqualTo(503);
				assertThat(exception.code()).isEqualTo("chat_runtime_unavailable");
			});
	}
}
