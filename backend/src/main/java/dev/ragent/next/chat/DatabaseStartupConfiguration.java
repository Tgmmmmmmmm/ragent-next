package dev.ragent.next.chat;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Profile("!test")
class DatabaseStartupConfiguration {

	@Bean
	FlywayMigrationStrategy guardedMigrationAndRecovery(SingleInstanceGuard instanceGuard,
			RunRecovery recovery) {
		return flyway -> {
			instanceGuard.acquireForStartup();
			try {
				flyway.migrate();
				instanceGuard.requireStartupOwnership();
				recovery.recoverInterruptedRuns();
				instanceGuard.requireStartupOwnership();
				instanceGuard.markReady();
			}
			catch (RuntimeException exception) {
				instanceGuard.close();
				throw exception;
			}
		};
	}
}
