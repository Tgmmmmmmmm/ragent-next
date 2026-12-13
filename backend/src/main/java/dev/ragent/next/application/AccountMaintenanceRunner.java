package dev.ragent.next.application;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

import dev.ragent.next.chat.InstanceOccupancyStore;
import dev.ragent.next.chat.ProductGrantMaintenanceService;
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
	private final ProductGrantMaintenanceService productGrants;
	private final RestoreVerificationService restoreVerification;

	public AccountMaintenanceRunner(AccountMaintenanceProperties properties, AccountRepository accounts,
			AccountChatCoordinator coordinator, PasswordEncoder passwordEncoder, Clock clock,
			ApplicationContext context, Environment environment, JdbcClient jdbc,
			InstanceOccupancyStore instanceOccupancy, ProductGrantMaintenanceService productGrants,
			RestoreVerificationService restoreVerification) {
		this.properties = properties;
		this.accounts = accounts;
		this.coordinator = coordinator;
		this.passwordEncoder = passwordEncoder;
		this.clock = clock;
		this.context = context;
		this.environment = environment;
		this.jdbc = jdbc;
		this.instanceOccupancy = instanceOccupancy;
		this.productGrants = productGrants;
		this.restoreVerification = restoreVerification;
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
			String result;
			if ("release-instance".equals(normalizedCommand)) {
				instanceOccupancy.releaseForMaintenance(instanceId());
				result = "released instance " + properties.instanceId();
			}
			else {
				requireInitializedSchema();
				result = execute(normalizedCommand);
			}
			log.info("Maintenance command completed: {}", result);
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

	private String execute(String command) {
		String username;
		switch (command) {
			case "create-account" -> {
				username = username();
				if (accounts.findByUsername(username).isPresent()) {
					throw new IllegalStateException("Account already exists");
				}
				accounts.create(UUID.randomUUID(), username, passwordHash(), clock.instant());
				return "created account " + username;
			}
			case "ensure-account" -> {
				username = username();
				if (accounts.findByUsername(username).isEmpty()) {
					accounts.create(UUID.randomUUID(), username, passwordHash(), clock.instant());
				}
				return "ensured account " + username;
			}
			case "disable-account" -> {
				username = username();
				if (!coordinator.disable(username)) {
					throw new IllegalStateException("Account does not exist");
				}
				return "disabled account " + username;
			}
			case "reset-password" -> {
				username = username();
				if (!coordinator.resetPassword(username, passwordHash())) {
					throw new IllegalStateException("Account does not exist");
				}
				return "reset password for " + username;
			}
			case "upsert-product-grant" -> {
				return productGrants.upsert(new ProductGrantMaintenanceService.GrantSpec(
						required(properties.grantKey(), "grant-key"),
						defaultIfBlank(properties.budgetScope(), properties.grantKey()),
						instant(properties.validFrom(), "valid-from"),
						instant(properties.expiresAt(), "expires-at"),
						requiredInt(properties.maxCalls(), "max-calls"),
						requiredInt(properties.maxInputTokens(), "max-input-tokens"),
						requiredInt(properties.maxOutputTokens(), "max-output-tokens"),
						requiredInt(properties.deadlineMs(), "deadline-ms"),
						requiredDecimal(properties.maxCostUsd(), "max-cost-usd"),
						requiredBoolean(properties.ragAllowed(), "rag-allowed")));
			}
			case "product-grant-status" -> {
				return productGrants.status(required(properties.grantKey(), "grant-key"));
			}
			case "revoke-product-grant" -> {
				return productGrants.changeState(required(properties.grantKey(), "grant-key"),
						"REVOKED", reason());
			}
			case "freeze-product-grant" -> {
				return productGrants.changeState(required(properties.grantKey(), "grant-key"),
						"FROZEN", reason());
			}
			case "resume-product-grant" -> {
				return productGrants.resume(required(properties.grantKey(), "grant-key"),
						required(properties.evidence(), "evidence"));
			}
			case "append-product-grant-budget" -> {
				return productGrants.appendBudget(required(properties.grantKey(), "grant-key"),
						requiredInt(properties.additionalCalls(), "additional-calls"),
						requiredDecimal(properties.additionalCostUsd(), "additional-cost-usd"),
						required(properties.evidence(), "evidence"));
			}
			case "confirm-product-budget-review" -> {
				return productGrants.confirmProductBudgetReview(
						required(properties.evidence(), "evidence"));
			}
			case "resolve-product-anomaly" -> {
				return productGrants.resolveProductAnomaly(
						uuid(properties.attemptId(), "attempt-id"),
						required(properties.evidence(), "evidence"));
			}
			case "resolve-unknown-attempt" -> {
				UUID attemptId = uuid(properties.attemptId(), "attempt-id");
				String evidence = required(properties.evidence(), "evidence");
				if ((properties.inputTokens() == null) != (properties.outputTokens() == null)) {
					throw new IllegalArgumentException(
							"input-tokens and output-tokens must be supplied together");
				}
				if (properties.inputTokens() == null && properties.outputTokens() == null) {
					return productGrants.resolveUnknownAttempt(
							ProductGrantMaintenanceService.UnknownResolution.released(
									attemptId, evidence));
				}
				int cached = properties.cachedInputTokens() == null
						? 0 : properties.cachedInputTokens();
				return productGrants.resolveUnknownAttempt(
						ProductGrantMaintenanceService.UnknownResolution.known(attemptId,
								requiredInt(properties.inputTokens(), "input-tokens"),
								requiredInt(properties.outputTokens(), "output-tokens"),
								cached, evidence));
			}
			case "verify-restored-database" -> {
				return restoreVerification.verifyCurrent();
			}
			default -> throw new IllegalArgumentException("Unknown maintenance command");
		}
	}

	private String required(String value, String name) {
		if (value == null || value.isBlank()) {
			throw new IllegalArgumentException(name + " is required");
		}
		return value.strip();
	}

	private String defaultIfBlank(String value, String fallback) {
		return value == null || value.isBlank() ? required(fallback, "grant-key") : value.strip();
	}

	private String reason() {
		return required(properties.stateReason(), "state-reason");
	}

	private int requiredInt(Integer value, String name) {
		if (value == null) {
			throw new IllegalArgumentException(name + " is required");
		}
		return value;
	}

	private BigDecimal requiredDecimal(BigDecimal value, String name) {
		if (value == null) {
			throw new IllegalArgumentException(name + " is required");
		}
		return value;
	}

	private boolean requiredBoolean(Boolean value, String name) {
		if (value == null) {
			throw new IllegalArgumentException(name + " is required");
		}
		return value;
	}

	private Instant instant(String value, String name) {
		try {
			return Instant.parse(required(value, name));
		}
		catch (RuntimeException exception) {
			throw new IllegalArgumentException(name + " must be an ISO-8601 instant", exception);
		}
	}

	private UUID uuid(String value, String name) {
		try {
			return UUID.fromString(required(value, name));
		}
		catch (RuntimeException exception) {
			throw new IllegalArgumentException(name + " must be a UUID", exception);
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
