package dev.ragent.next.chat;

import java.net.URI;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Pattern;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

public final class PostgresTestSupport {

	private static final String POSTGRES_IMAGE =
			"pgvector/pgvector:pg17@sha256:5b07d56d9dff59b4dcfa6bb385f1870c9c4a2f30389bab4444e8d361e0739061";
	private static final Pattern DATABASE_NAME = Pattern.compile("[a-z0-9_]+");
	private static final ConcurrentMap<String, Class<?>> CREATED_DATABASES =
			new java.util.concurrent.ConcurrentHashMap<>();
	private static final StackWalker STACK_WALKER =
			StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

	private static final String URL;
	private static final String USERNAME;
	private static final String PASSWORD;

	static {
		String externalUrl = System.getenv("RAGENT_TEST_DB_URL");
		if (externalUrl != null && !externalUrl.isBlank()) {
			URL = externalUrl;
			USERNAME = environmentOrDefault("RAGENT_TEST_DB_USER", "ragent");
			PASSWORD = environmentOrDefault("RAGENT_TEST_DB_PASSWORD", "ragent");
		}
		else {
			PostgreSQLContainer<?> container = new PostgreSQLContainer<>(
					DockerImageName.parse(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres"))
				.withDatabaseName("ragent")
				.withUsername("ragent")
				.withPassword("ragent");
			container.start();
			URL = container.getJdbcUrl();
			USERNAME = container.getUsername();
			PASSWORD = container.getPassword();
		}
		if (externalUrl != null && !externalUrl.isBlank()) {
			Runtime.getRuntime().addShutdownHook(new Thread(() -> {
				try {
					dropCreatedDatabases();
				}
				catch (RuntimeException exception) {
					System.err.println(
							"ISOLATED_TEST_DATABASE_CLEANUP_FAILED: " + exception.getMessage());
				}
			}, "isolated-postgres-test-cleanup"));
		}
	}

	private PostgresTestSupport() {
	}

	public static void register(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> URL);
		registry.add("spring.datasource.username", () -> USERNAME);
		registry.add("spring.datasource.password", () -> PASSWORD);
	}

	public static String jdbcUrl() {
		return URL;
	}

	public static String username() {
		return USERNAME;
	}

	public static String password() {
		return PASSWORD;
	}

	public static String createIsolatedDatabase(String prefix) {
		if (prefix == null || !DATABASE_NAME.matcher(prefix).matches()) {
			throw new IllegalArgumentException("Invalid isolated PostgreSQL database prefix");
		}
		String databaseName = prefix + "_" + UUID.randomUUID().toString().replace("-", "");
		URI uri = URI.create(URL.substring("jdbc:".length()));
		int port = uri.getPort() < 0 ? 5432 : uri.getPort();
		String serverUrl = "jdbc:postgresql://" + uri.getHost() + ":" + port + "/postgres";
		try (Connection connection = DriverManager.getConnection(serverUrl, USERNAME, PASSWORD);
				Statement statement = connection.createStatement()) {
			statement.execute("create database " + databaseName);
			CREATED_DATABASES.put(databaseName, callerClass());
		}
		catch (Exception exception) {
			throw new IllegalStateException("Unable to create isolated PostgreSQL test database",
					exception);
		}
		return "jdbc:postgresql://" + uri.getHost() + ":" + port + "/" + databaseName;
	}

	public static void dropCreatedDatabases() {
		dropCreatedDatabases(List.copyOf(CREATED_DATABASES.keySet()));
	}

	public static void dropCreatedDatabases(Class<?> owner) {
		List<String> databases = CREATED_DATABASES.entrySet()
			.stream()
			.filter(entry -> entry.getValue().equals(owner))
			.map(java.util.Map.Entry::getKey)
			.toList();
		dropCreatedDatabases(databases);
	}

	private static void dropCreatedDatabases(List<String> databases) {
		if (databases.isEmpty()) {
			return;
		}
		URI uri = URI.create(URL.substring("jdbc:".length()));
		int port = uri.getPort() < 0 ? 5432 : uri.getPort();
		String serverUrl = "jdbc:postgresql://" + uri.getHost() + ":" + port + "/postgres";
		List<String> failures = new ArrayList<>();
		try (Connection connection = DriverManager.getConnection(serverUrl, USERNAME, PASSWORD);
				Statement statement = connection.createStatement()) {
			waitForIdleDatabases(connection, databases);
			for (String database : databases) {
				try {
					statement.execute("drop database if exists \"" + database + "\" with (force)");
					CREATED_DATABASES.remove(database);
				}
				catch (Exception exception) {
					failures.add(database + ": " + exception.getMessage());
				}
			}
		}
		catch (Exception exception) {
			throw new IllegalStateException(
					"Unable to connect while dropping isolated PostgreSQL test databases",
					exception);
		}
		if (!failures.isEmpty()) {
			throw new IllegalStateException(
					"Unable to drop isolated PostgreSQL test databases: " + String.join("; ", failures));
		}
	}

	private static Class<?> callerClass() {
		return STACK_WALKER.walk(frames -> frames
			.dropWhile(frame -> frame.getDeclaringClass().equals(PostgresTestSupport.class))
			.findFirst()
			.orElseThrow(() -> new IllegalStateException(
					"Unable to determine isolated database owner"))
			.getDeclaringClass());
	}

	private static void waitForIdleDatabases(Connection connection, List<String> databases)
			throws java.sql.SQLException {
		long deadline = System.nanoTime() + 5_000_000_000L;
		try (PreparedStatement statement = connection.prepareStatement(
				"select count(*) from pg_stat_activity where datname = ?")) {
			while (System.nanoTime() < deadline) {
				boolean busy = false;
				for (String database : databases) {
					statement.setString(1, database);
					try (ResultSet result = statement.executeQuery()) {
						if (result.next() && result.getLong(1) != 0) {
							busy = true;
						}
					}
				}
				if (!busy) {
					return;
				}
				try {
					Thread.sleep(100);
				}
				catch (InterruptedException exception) {
					Thread.currentThread().interrupt();
					return;
				}
			}
		}
	}

	private static String environmentOrDefault(String name, String fallback) {
		String value = System.getenv(name);
		return value == null || value.isBlank() ? fallback : value;
	}

}
