package dev.ragent.next.application;

import java.time.Clock;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

import dev.ragent.next.chat.InstanceOccupancyStore;
import dev.ragent.next.identity.AccountMaintenanceProperties;
import dev.ragent.next.identity.AccountRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

@Component
public class AccountMaintenanceRunner implements ApplicationRunner {

	private static final Logger log = LoggerFactory.getLogger(AccountMaintenanceRunner.class);
	private static final Pattern USERNAME_PATTERN = Pattern.compile("[a-z0-9][a-z0-9._-]{2,63}");
	private static final String PASSWORD_ENV = "RAGENT_MAINTENANCE_PASSWORD";

	private final AccountMaintenanceProperties properties;
	private final AccountRepository accounts;
	private final AccountChatCoordinator coordinator;
	private final PasswordEncoder passwordEncoder;
	private final Clock clock;
	private final ApplicationContext context;
	private final Environment environment;
	private final JdbcClient jdbc;
	private final InstanceOccupancyStore instanceOccupancy;

	public AccountMaintenanceRunner(AccountMaintenanceProperties properties, AccountRepository accounts,
			AccountChatCoordinator coordinator, PasswordEncoder passwordEncoder, Clock clock,
			ApplicationContext context, Environment environment, JdbcClient jdbc,
			InstanceOccupancyStore instanceOccupancy) {
		this.properties = properties;
		this.accounts = accounts;
		this.coordinator = coordinator;
		this.passwordEncoder = passwordEncoder;
		this.clock = clock;
		this.context = context;
		this.environment = environment;
		this.jdbc = jdbc;
		this.instanceOccupancy = instanceOccupancy;
	}

	@Override
	public void run(ApplicationArguments args) {
		String command = properties.command();
		if (command == null || command.isBlank()) {
			return;
		}
		int code;
		try {
			if (!environment.acceptsProfiles(Profiles.of("maintenance"))) {
				throw new IllegalStateException(
						"Account maintenance requires the 'maintenance' profile");
			}
			String normalizedCommand = command.strip();
			if ("release-instance".equals(normalizedCommand)) {
				instanceOccupancy.releaseForMaintenance(instanceId());
			}
			else {
				requireInitializedSchema();
				execute(normalizedCommand);
			}
			log.info("Account maintenance command completed: {}", command.strip());
			code = 0;
		}
		catch (RuntimeException exception) {
			log.error("Account maintenance command failed: {}", exception.getMessage());
			code = 1;
		}
		final int exitCode = code;
		if (environment.getProperty("app.maintenance.exit-enabled", Boolean.class, true)) {
			System.exit(SpringApplication.exit(context, () -> exitCode));
		}
	}

	private void execute(String command) {
		String username = username();
		switch (command) {
			case "create-account" -> {
				if (accounts.findByUsername(username).isPresent()) {
					throw new IllegalStateException("Account already exists");
				}
				accounts.create(UUID.randomUUID(), username, passwordHash(), clock.instant());
			}
			case "ensure-account" -> {
				if (accounts.findByUsername(username).isEmpty()) {
					accounts.create(UUID.randomUUID(), username, passwordHash(), clock.instant());
				}
			}
			case "disable-account" -> {
				if (!coordinator.disable(username)) {
					throw new IllegalStateException("Account does not exist");
				}
			}
			case "reset-password" -> {
				if (!coordinator.resetPassword(username, passwordHash())) {
					throw new IllegalStateException("Account does not exist");
				}
			}
			default -> throw new IllegalArgumentException("Unknown account maintenance command");
		}
	}

	private String username() {
		String raw = properties.username();
		if (raw == null || raw.isBlank()) {
			throw new IllegalArgumentException("Account username is required");
		}
		String username = raw.strip().toLowerCase(Locale.ROOT);
		if (!USERNAME_PATTERN.matcher(username).matches()) {
			throw new IllegalArgumentException(
					"Account username must match [a-z0-9][a-z0-9._-]{2,63}");
		}
		return username;
	}

	private UUID instanceId() {
		String raw = properties.instanceId();
		if (raw == null || raw.isBlank()) {
			throw new IllegalArgumentException("Exact old instance ID is required");
		}
		try {
			return UUID.fromString(raw.strip());
		}
		catch (IllegalArgumentException exception) {
			throw new IllegalArgumentException("Old instance ID must be a UUID", exception);
		}
	}

	private String passwordHash() {
		String password = System.getenv(PASSWORD_ENV);
		if (password == null || password.length() < 12 || password.length() > 128) {
			throw new IllegalArgumentException(PASSWORD_ENV + " must contain 12 to 128 characters");
		}
		return passwordEncoder.encode(password);
	}

	private void requireInitializedSchema() {
		Boolean initialized = jdbc.sql("select to_regclass('public.account') is not null")
			.query(Boolean.class)
			.single();
		if (!Boolean.TRUE.equals(initialized)) {
			throw new IllegalStateException(
					"Database schema is not initialized; start the Web application or apply migrations first");
		}
	}

}
