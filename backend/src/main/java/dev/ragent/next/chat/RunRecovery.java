package dev.ragent.next.chat;

import java.time.Clock;
import java.sql.Timestamp;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class RunRecovery {

	private static final Logger log = LoggerFactory.getLogger(RunRecovery.class);

	private final JdbcClient jdbc;
	private final Clock clock;
	private final TransactionTemplate transaction;

	public RunRecovery(DataSource dataSource, Clock clock) {
		this.jdbc = JdbcClient.create(dataSource);
		this.clock = clock;
		this.transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
	}

	void recoverInterruptedRuns() {
		RecoveryCounts counts = transaction.execute(status -> recoverInTransaction());
		int interrupted = counts == null ? 0 : counts.interrupted();
		int unfinishedBookkeeping = counts == null ? 0 : counts.unfinishedBookkeeping();
		if (interrupted > 0 || unfinishedBookkeeping > 0) {
			log.info("Recovered {} interrupted and {} terminal Runs with unfinished exit bookkeeping",
					interrupted, unfinishedBookkeeping);
		}
	}

	private RecoveryCounts recoverInTransaction() {
		Timestamp now = Timestamp.from(clock.instant());
		markUnknownAttemptsForRunningRuns(now);
		int interrupted = jdbc.sql("""
				update chat_run r
				set status = 'FAILED',
					failure_code = case
						when exists (select 1 from model_attempt a where a.run_id = r.id)
							then 'restart_after_possible_dispatch'
						else 'restart_before_dispatch'
					end,
					ended_at = :now,
					recovered_at = :now
				where r.status = 'RUNNING'
				""")
			.param("now", now)
			.update();
		int unfinishedBookkeeping = jdbc.sql("""
				update chat_run
				set recovered_at = :now
				where status <> 'RUNNING'
					and worker_exited_at is null
					and recovered_at is null
				""")
			.param("now", now)
			.update();
		jdbc.sql("""
				update model_attempt a
				set provider_result = 'UNKNOWN',
					dispatch_state = 'FINISHED',
					settled_at = coalesce(a.settled_at, :now),
					updated_at = :now
				from chat_run r
				where r.id = a.run_id
					and r.recovered_at = :now
					and a.provider_result is null
				""")
			.param("now", now)
			.update();
		return new RecoveryCounts(interrupted, unfinishedBookkeeping);
	}

	private void markUnknownAttemptsForRunningRuns(Timestamp now) {
		jdbc.sql("""
				update model_attempt a
				set provider_result = 'UNKNOWN',
					dispatch_state = 'FINISHED',
					settled_at = coalesce(a.settled_at, :now),
					updated_at = :now
				from chat_run r
				where r.id = a.run_id
					and r.status = 'RUNNING'
					and a.provider_result is null
				""")
			.param("now", now)
			.update();
	}

	private record RecoveryCounts(int interrupted, int unfinishedBookkeeping) {
	}

}
