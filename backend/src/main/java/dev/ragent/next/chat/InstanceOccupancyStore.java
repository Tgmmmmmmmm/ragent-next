package dev.ragent.next.chat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import javax.sql.DataSource;

import org.springframework.stereotype.Component;

/**
 * Minimal bootstrap metadata outside the business Flyway history. The single
 * row survives advisory-lock loss and can only be cleared by the owning
 * runtime after a confirmed drain or by explicit maintenance confirmation.
 */
@Component
public final class InstanceOccupancyStore {

	private static final String BOOTSTRAP_SCHEMA = "ragent_runtime";

	private final DataSource dataSource;

	InstanceOccupancyStore(DataSource dataSource) {
		this.dataSource = dataSource;
	}

	void claim(Connection lockConnection, UUID instanceId, Instant acquiredAt) {
		boolean previousAutoCommit = autoCommit(lockConnection);
		try {
			lockConnection.setAutoCommit(false);
			createBootstrapTable(lockConnection);
			int inserted;
			try (PreparedStatement statement = lockConnection.prepareStatement("""
					insert into ragent_runtime.instance_occupancy (id, instance_id, acquired_at)
					values (1, ?, ?)
					on conflict (id) do nothing
					""")) {
				statement.setObject(1, instanceId);
				statement.setTimestamp(2, Timestamp.from(acquiredAt));
				inserted = statement.executeUpdate();
			}
			if (inserted != 1) {
				UUID owner = current(lockConnection)
					.orElseThrow(() -> new IllegalStateException(
							"Instance occupancy disappeared during startup claim"));
				lockConnection.rollback();
				throw new IllegalStateException(
						"Previous Ragent Next instance occupancy is still active: " + owner);
			}
			lockConnection.commit();
		}
		catch (SQLException exception) {
			rollbackQuietly(lockConnection);
			throw new IllegalStateException("Unable to establish persistent instance occupancy",
					exception);
		}
		finally {
			restoreAutoCommit(lockConnection, previousAutoCommit);
		}
	}

	Optional<UUID> current(Connection lockConnection) {
		try {
			try (Statement statement = lockConnection.createStatement();
					ResultSet result = statement.executeQuery(
							"select instance_id from ragent_runtime.instance_occupancy where id = 1")) {
				return result.next()
						? Optional.of(result.getObject(1, UUID.class))
						: Optional.empty();
			}
		}
		catch (SQLException exception) {
			throw new IllegalStateException("Unable to read persistent instance occupancy",
					exception);
		}
	}

	void assertOwned(Connection lockConnection, UUID instanceId) {
		UUID owner = current(lockConnection)
			.orElseThrow(() -> new IllegalStateException("No persistent web instance owns the runtime"));
		if (!instanceId.equals(owner)) {
			throw new IllegalStateException(
					"Persistent runtime ownership belongs to another instance: " + owner);
		}
	}

	boolean clearOwned(Connection lockConnection, UUID instanceId) {
		boolean previousAutoCommit = autoCommit(lockConnection);
		try {
			lockConnection.setAutoCommit(false);
			int deleted;
			try (PreparedStatement statement = lockConnection.prepareStatement("""
					delete from ragent_runtime.instance_occupancy
					where id = 1 and instance_id = ?
					""")) {
				statement.setObject(1, instanceId);
				deleted = statement.executeUpdate();
			}
			if (deleted == 1) {
				lockConnection.commit();
				return true;
			}
			lockConnection.rollback();
			return false;
		}
		catch (SQLException exception) {
			rollbackQuietly(lockConnection);
			throw new IllegalStateException("Unable to clear persistent instance occupancy",
					exception);
		}
		finally {
			restoreAutoCommit(lockConnection, previousAutoCommit);
		}
	}

	boolean hasUnfinishedRuns(Connection lockConnection, UUID instanceId) throws SQLException {
		try (PreparedStatement statement = lockConnection.prepareStatement("""
				select exists (
					select 1
					from chat_run
					where instance_id = ?
						and worker_exited_at is null
						and recovered_at is null
				)
				or exists (
					select 1
					from knowledge_document_version
					where status = 'PROCESSING'
				)
				""")) {
			statement.setObject(1, instanceId);
			try (ResultSet result = statement.executeQuery()) {
				return result.next() && result.getBoolean(1);
			}
		}
	}

	public UUID releaseForMaintenance(UUID expectedInstanceId) {
		try (Connection connection = dataSource.getConnection()) {
			connection.setAutoCommit(false);
			if (!tryAdvisoryLock(connection)) {
				connection.rollback();
				throw new IllegalStateException(
						"A live web runtime still holds the advisory lock; stop it before release");
			}
			createBootstrapTable(connection);
			UUID current;
			try (Statement statement = connection.createStatement();
					ResultSet result = statement.executeQuery(
							"select instance_id from ragent_runtime.instance_occupancy where id = 1 for update")) {
				if (!result.next()) {
					connection.rollback();
					throw new IllegalStateException("No persistent web instance occupancy exists");
				}
				current = result.getObject(1, UUID.class);
			}
			if (!expectedInstanceId.equals(current)) {
				connection.rollback();
				throw new IllegalStateException(
						"Instance ID mismatch; persistent occupancy belongs to: " + current);
			}
			try (PreparedStatement statement = connection.prepareStatement("""
					delete from ragent_runtime.instance_occupancy
					where id = 1 and instance_id = ?
					""")) {
				statement.setObject(1, expectedInstanceId);
				if (statement.executeUpdate() != 1) {
					throw new IllegalStateException("Persistent occupancy changed during release");
				}
			}
			connection.commit();
			return current;
		}
		catch (SQLException exception) {
			throw new IllegalStateException("Unable to release persistent instance occupancy",
					exception);
		}
	}

	private boolean tryAdvisoryLock(Connection connection) throws SQLException {
		try (Statement statement = connection.createStatement();
				ResultSet result = statement.executeQuery(
						"select pg_try_advisory_lock(" + ChatDatabase.INSTANCE_LOCK_KEY + ")")) {
			return result.next() && result.getBoolean(1);
		}
	}

	private void createBootstrapTable(Connection connection) throws SQLException {
		try (Statement statement = connection.createStatement()) {
			statement.execute("create schema if not exists " + BOOTSTRAP_SCHEMA);
			statement.execute("""
					create table if not exists ragent_runtime.instance_occupancy (
						id smallint primary key,
						instance_id uuid not null,
						acquired_at timestamptz not null,
						constraint instance_occupancy_singleton check (id = 1)
					)
					""");
		}
	}

	private boolean autoCommit(Connection connection) {
		try {
			return connection.getAutoCommit();
		}
		catch (SQLException exception) {
			throw new IllegalStateException("Unable to inspect database connection state", exception);
		}
	}

	private void restoreAutoCommit(Connection connection, boolean autoCommit) {
		try {
			connection.setAutoCommit(autoCommit);
		}
		catch (SQLException exception) {
			throw new IllegalStateException("Unable to restore database connection state", exception);
		}
	}

	private void rollbackQuietly(Connection connection) {
		try {
			connection.rollback();
		}
		catch (SQLException exception) {
			// Preserve the primary failure.
		}
	}
}
