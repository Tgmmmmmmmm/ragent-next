package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import dev.ragent.next.RagentNextApplication;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;

@SpringBootTest
class MaintenanceIsolationTests extends PostgresIntegrationTest {

	@Autowired
	private ChatStore store;

	@Autowired
	private Environment environment;

	@Test
	void maintenanceContextDoesNotMigrateOrRecoverTheRunningWebInstance() {
		UUID conversationId = UUID.randomUUID();
		ChatStore.AcceptedRun active = store.accept(TEST_ACCOUNT_ID, 0, conversationId, UUID.randomUUID(), true,
				"Synthetic active during maintenance");
		UUID maintenanceTarget = UUID.randomUUID();
		jdbc.sql("""
				insert into account
					(id, username, password_hash, enabled, session_version, created_at, updated_at)
				values (:id, 'maintenance-target', :hash, true, 0, :now, :now)
				""")
			.param("id", maintenanceTarget)
			.param("hash", TEST_PASSWORD_HASH)
			.param("now", Timestamp.from(Instant.now()))
			.update();

		ConfigurableApplicationContext maintenance = new SpringApplicationBuilder(RagentNextApplication.class)
			.web(WebApplicationType.NONE)
			.run(
					"--spring.profiles.active=maintenance",
					"--server.port=0",
					"--spring.datasource.url=" + environment.getRequiredProperty("spring.datasource.url"),
					"--spring.datasource.username="
							+ environment.getRequiredProperty("spring.datasource.username"),
					"--spring.datasource.password="
							+ environment.getRequiredProperty("spring.datasource.password"),
					"--app.maintenance.command=disable-account",
					"--app.maintenance.username=maintenance-target",
					"--app.maintenance.exit-enabled=false");
		try {
			assertThat(maintenance.getBeanNamesForType(Flyway.class)).isEmpty();
			assertThat(maintenance.getBeanNamesForType(RunRecovery.class)).isEmpty();
			assertThat(maintenance.getBeanNamesForType(ScheduledAnnotationBeanPostProcessor.class))
				.isEmpty();
			assertThat(jdbc.sql("select enabled from account where id = :id")
				.param("id", maintenanceTarget)
				.query(Boolean.class)
				.single()).isFalse();
			assertThat(store.status(TEST_ACCOUNT_ID, conversationId, active.runId()))
				.contains(RunStatus.RUNNING);
			RunMarker marker = jdbc.sql("""
					select recovered_at, worker_exited_at from chat_run where id = :runId
					""")
				.param("runId", active.runId())
				.query((rs, row) -> new RunMarker(rs.getTimestamp("recovered_at") != null,
						rs.getTimestamp("worker_exited_at") != null))
				.single();
			assertThat(marker.recovered()).isFalse();
			assertThat(marker.workerExited()).isFalse();
		}
		finally {
			maintenance.close();
			store.fail(active, "cleanup");
			store.workerExited(active);
		}
	}

	private record RunMarker(boolean recovered, boolean workerExited) {
	}

}
