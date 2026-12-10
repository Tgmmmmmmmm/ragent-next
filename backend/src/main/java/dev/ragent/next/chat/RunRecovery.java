package dev.ragent.next.chat;

import java.sql.Timestamp;
import java.time.Clock;

import jakarta.annotation.PostConstruct;

import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class RunRecovery {

	private static final Logger log = LoggerFactory.getLogger(RunRecovery.class);

	private final JdbcClient jdbc;
	private final Clock clock;
	private final Flyway flyway;

	public RunRecovery(JdbcClient jdbc, Clock clock, Flyway flyway) {
		this.jdbc = jdbc;
		this.clock = clock;
		this.flyway = flyway;
	}

	@PostConstruct
	void recoverInterruptedRuns() {
		flyway.migrate();
		int recovered = jdbc.sql("""
				update chat_run
				set status = 'FAILED',
					failure_code = 'restart_interrupted',
					ended_at = :now,
					recovered_at = :now
				where status = 'RUNNING'
				""")
			.param("now", Timestamp.from(clock.instant()))
			.update();
		if (recovered > 0) {
			log.info("Recovered {} interrupted Run records after restart", recovered);
		}
	}

}
