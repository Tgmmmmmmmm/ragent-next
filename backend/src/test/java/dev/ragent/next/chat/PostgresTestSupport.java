package dev.ragent.next.chat;

import java.net.URI;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.UUID;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

public final class PostgresTestSupport {

	private static final String POSTGRES_IMAGE =
			"postgres:17-alpine@sha256:cc4e2396139bef278ab10859a6c70354cdf388d845381a01ca0aadce12f104c0";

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
	}

	private PostgresTestSupport() {
	}

	public static void register(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> URL);
		registry.add("spring.datasource.username", () -> USERNAME);
		registry.add("spring.datasource.password", () -> PASSWORD);
	}

	static String jdbcUrl() {
		return URL;
	}

	static String username() {
		return USERNAME;
	}

	static String password() {
		return PASSWORD;
	}

	static String createIsolatedDatabase(String prefix) {
		String databaseName = prefix + "_" + UUID.randomUUID().toString().replace("-", "");
		URI uri = URI.create(URL.substring("jdbc:".length()));
		int port = uri.getPort() < 0 ? 5432 : uri.getPort();
		String serverUrl = "jdbc:postgresql://" + uri.getHost() + ":" + port + "/postgres";
		try (Connection connection = DriverManager.getConnection(serverUrl, USERNAME, PASSWORD);
				Statement statement = connection.createStatement()) {
			statement.execute("create database " + databaseName);
		}
		catch (Exception exception) {
			throw new IllegalStateException("Unable to create isolated PostgreSQL test database",
					exception);
		}
		return "jdbc:postgresql://" + uri.getHost() + ":" + port + "/" + databaseName;
	}

	private static String environmentOrDefault(String name, String fallback) {
		String value = System.getenv(name);
		return value == null || value.isBlank() ? fallback : value;
	}

}
