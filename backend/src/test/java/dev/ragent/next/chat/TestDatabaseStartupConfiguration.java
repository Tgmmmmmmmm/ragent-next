package dev.ragent.next.chat;

import javax.sql.DataSource;

import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * Test-only startup equivalent. Production lock enforcement has no runtime
 * disable switch.
 */
@Configuration(proxyBeanMethods = false)
@Profile("test")
class TestDatabaseStartupConfiguration {

	@Bean
	SingleInstanceGuard singleInstanceGuard(DataSource dataSource) {
		return new SingleInstanceGuard(dataSource, false);
	}

	@Bean
	FlywayMigrationStrategy testMigrationAndRecovery(SingleInstanceGuard instanceGuard,
			RunRecovery recovery) {
		return flyway -> {
			instanceGuard.acquireForStartup();
			flyway.migrate();
			recovery.recoverInterruptedRuns();
			instanceGuard.markReady();
		};
	}
}
