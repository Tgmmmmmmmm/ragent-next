package dev.ragent.next.chat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import javax.sql.DataSource;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Holds one PostgreSQL session advisory lock for the lifetime of the web
 * runtime. The dedicated connection is released only after a clean shutdown
 * or after the runtime has already been marked unavailable.
 */
@Component
@Profile("!test")
public final class SingleInstanceGuard {

	private static final Logger log = LoggerFactory.getLogger(SingleInstanceGuard.class);

	private enum State {
		NEW,
		STARTING,
		READY,
		LOST
	}

	private final DataSource dataSource;
	private final boolean enabled;
	private State state = State.NEW;
	private Connection lockConnection;

	@Autowired
	SingleInstanceGuard(DataSource dataSource) {
		this(dataSource, true);
	}

	SingleInstanceGuard(DataSource dataSource, boolean enabled) {
		this.dataSource = dataSource;
		this.enabled = enabled;
	}

	synchronized void acquireForStartup() {
		if (state != State.NEW) {
			throw new IllegalStateException("Single-instance guard has already been initialized");
		}
		if (!enabled) {
			state = State.READY;
			return;
		}
		state = State.STARTING;
		try {
			lockConnection = dataSource.getConnection();
			boolean acquired;
			try (Statement statement = lockConnection.createStatement();
					ResultSet result = statement.executeQuery(
							"select pg_try_advisory_lock(" + ChatDatabase.INSTANCE_LOCK_KEY + ")")) {
				acquired = result.next() && result.getBoolean(1);
			}
			if (!acquired) {
				closeLockConnection();
				state = State.LOST;
				throw new IllegalStateException(
						"Another Ragent Next web instance already owns the database runtime lock");
			}
		}
		catch (SQLException exception) {
			closeLockConnection();
			state = State.LOST;
			throw new IllegalStateException("Unable to acquire the single-instance database lock",
					exception);
		}
	}

	synchronized void markReady() {
		if (state != State.STARTING && state != State.READY) {
			throw new IllegalStateException("Single-instance guard is not available");
		}
		state = State.READY;
	}

	public synchronized void requireReady() {
		if (state != State.READY) {
			throw ChatApiException.unavailable("Chat runtime is not available.");
		}
		if (enabled && !lockHealthy()) {
			markLost();
			throw ChatApiException.unavailable("The single-instance database lock was lost.");
		}
	}

	@Scheduled(fixedDelayString = "${app.runtime.instance-lock-check-interval:1s}")
	void verifyLock() {
		if (!enabled) {
			return;
		}
		synchronized (this) {
			if (state == State.READY && !lockHealthy()) {
				markLost();
			}
		}
	}

	boolean isReady() {
		synchronized (this) {
			return state == State.READY && (!enabled || lockHealthy());
		}
	}

	int lockBackendPid() {
		synchronized (this) {
			if (lockConnection == null) {
				throw new IllegalStateException("No single-instance lock connection");
			}
			try (Statement statement = lockConnection.createStatement();
					ResultSet result = statement.executeQuery("select pg_backend_pid()")) {
				if (!result.next()) {
					throw new IllegalStateException("PostgreSQL did not return the lock backend PID");
				}
				return result.getInt(1);
			}
			catch (SQLException exception) {
				throw new IllegalStateException("Unable to read the lock backend PID", exception);
			}
		}
	}

	private boolean lockHealthy() {
		try {
			return lockConnection != null && !lockConnection.isClosed() && lockConnection.isValid(2);
		}
		catch (SQLException exception) {
			return false;
		}
	}

	private void markLost() {
		if (state != State.LOST) {
			log.error("Single-instance runtime lock was lost; new dispatch is disabled");
		}
		state = State.LOST;
		closeLockConnection();
	}

	@PreDestroy
	synchronized void close() {
		closeLockConnection();
		if (state != State.LOST) {
			state = State.NEW;
		}
	}

	private void closeLockConnection() {
		if (lockConnection == null) {
			return;
		}
		try {
			lockConnection.close();
		}
		catch (SQLException exception) {
			log.warn("Unable to close the single-instance lock connection", exception);
		}
		finally {
			lockConnection = null;
		}
	}
}
