package dev.ragent.next.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.time.Clock;

import dev.ragent.next.chat.InstanceOccupancyStore;
import dev.ragent.next.chat.ProductGrantMaintenanceService;
import dev.ragent.next.identity.AccountMaintenanceProperties;
import dev.ragent.next.identity.AccountRepository;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;

class AccountMaintenanceRunnerTests {

	@Test
	void productGrantStatusReturnsTheServiceResult() throws Exception {
		AccountMaintenanceProperties properties = mock(AccountMaintenanceProperties.class);
		ProductGrantMaintenanceService grants = mock(ProductGrantMaintenanceService.class);
		when(properties.grantKey()).thenReturn("synthetic-grant");
		when(grants.status("synthetic-grant")).thenReturn("state=ACTIVE calls=0/2");

		assertThat(execute(properties, grants, "product-grant-status"))
			.isEqualTo("state=ACTIVE calls=0/2");
	}

	@Test
	void revokeProductGrantReturnsTheServiceResult() throws Exception {
		AccountMaintenanceProperties properties = mock(AccountMaintenanceProperties.class);
		ProductGrantMaintenanceService grants = mock(ProductGrantMaintenanceService.class);
		when(properties.grantKey()).thenReturn("synthetic-grant");
		when(properties.stateReason()).thenReturn("synthetic close");
		when(grants.changeState("synthetic-grant", "REVOKED", "synthetic close"))
			.thenReturn("changed synthetic-grant to REVOKED");

		assertThat(execute(properties, grants, "revoke-product-grant"))
			.isEqualTo("changed synthetic-grant to REVOKED");
	}

	private static String execute(AccountMaintenanceProperties properties,
			ProductGrantMaintenanceService grants, String command) throws Exception {
		AccountMaintenanceRunner runner = new AccountMaintenanceRunner(properties,
				mock(AccountRepository.class), mock(AccountChatCoordinator.class),
				mock(PasswordEncoder.class), Clock.systemUTC(), mock(ApplicationContext.class),
				mock(Environment.class), mock(JdbcClient.class), mock(InstanceOccupancyStore.class),
				grants, mock(RestoreVerificationService.class));
		Method execute = AccountMaintenanceRunner.class.getDeclaredMethod("execute", String.class);
		execute.setAccessible(true);
		return (String) execute.invoke(runner, command);
	}
}
