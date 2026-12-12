package dev.ragent.next.chat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

import javax.sql.DataSource;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import dev.ragent.next.lifecycle.RuntimeExecutionGuard;
import dev.ragent.next.lifecycle.RuntimeGuardUnavailableException;

/**
 * Holds one PostgreSQL session advisory lock for the lifetime of the web
 * runtime. The dedicated connection is released only after a clean shutdown
 * or after the runtime has already been marked unavailable.
 */
@Component
@Profile("!test")
public final class SingleInstanceGuard implements RuntimeExecutionGuard {

	private static final Logger log = LoggerFactory.getLogger(SingleInstanceGuard.class);

	private enum State {
		NEW,
		STARTING,
		READY,
		STOPPING,
		CLOSED,
		LOST
	}

	private final DataSource dataSource;
	private final InstanceOccupancyStore occupancy;
	private final Clock clock;
	private final boolean enabled;
	private final UUID instanceId;
	private final Object lockConnectionMonitor = new Object();
	private final ReentrantReadWriteLock executionPermits = new ReentrantReadWriteLock(true);
	private volatile State state = State.NEW;
	private volatile boolean permitsClosed;
	private Connection lockConnection;

	@Autowired
	SingleInstanceGuard(DataSource dataSource, InstanceOccupancyStore occupancy, Clock clock) {
		this(dataSource, occupancy, clock, true);
	}

	SingleInstanceGuard(DataSource dataSource, boolean enabled) {
		this(dataSource, new InstanceOccupancyStore(dataSource), Clock.systemUTC(), enabled);
	}

	SingleInstanceGuard(DataSource dataSource, InstanceOccupancyStore occupancy, Clock clock,
			boolean enabled) {
		this.dataSource = dataSource;
		this.occupancy = occupancy;
		this.clock = clock;
		this.enabled = enabled;
		this.instanceId = enabled
				? UUID.randomUUID()
				: UUID.nameUUIDFromBytes("ragent-next-test-instance".getBytes(StandardCharsets.UTF_8));
	}

	synchronized void acquireForStartup() {
		if (state != State.NEW) {
			throw new IllegalStateException("Single-instance guard has already been initialized");
		}
		state = State.STARTING;
		if (!enabled) {
			return;
		}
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
			occupancy.claim(lockConnection, instanceId, clock.instant());
		}
		catch (SQLException exception) {
			closeLockConnection();
			state = State.LOST;
			throw new IllegalStateException("Unable to acquire the single-instance database lock",
					exception);
		}
		catch (RuntimeException exception) {
			closeLockConnection();
			state = State.LOST;
			throw exception;
		}
	}

	synchronized void markReady() {
		if (state != State.STARTING) {
			throw new IllegalStateException("Single-instance startup is no longer active");
		}
		if (enabled) {
			requirePersistentOwnership();
		}
		state = State.READY;
	}

	synchronized void requireStartupOwnership() {
		if (state != State.STARTING) {
			throw new IllegalStateException("Single-instance startup is no longer active");
		}
		if (enabled) {
			requirePersistentOwnership();
		}
	}

	public void requireReady() {
		withExecutionPermit(() -> null);
	}

	<T> T withExecutionPermit(Supplier<T> operation) {
		try {
			try (Permit ignored = acquire()) {
				return operation.get();
			}
		}
		catch (RuntimeGuardUnavailableException exception) {
			throw ChatApiException.unavailable(exception.getMessage());
		}
	}

	@Override
	public Permit acquire() {
		Lock permit = executionPermits.readLock();
		permit.lock();
		boolean ownershipLost = false;
		boolean handedOff = false;
		try {
			if (permitsClosed || state != State.READY) {
				throw new RuntimeGuardUnavailableException("Runtime is not available.");
			}
			if (enabled && (!lockHealthy() || !persistentOwnershipHealthy())) {
				permitsClosed = true;
				ownershipLost = true;
			}
			else {
				handedOff = true;
				return permit::unlock;
			}
		}
		finally {
			if (!handedOff) {
				permit.unlock();
			}
		}
		if (ownershipLost) {
			markLost();
		}
		throw new RuntimeGuardUnavailableException(
				"The single-instance database lock was lost.");
	}

	@Scheduled(fixedDelayString = "${app.runtime.instance-lock-check-interval:1s}")
	void verifyLock() {
		if (!enabled) {
			return;
		}
		synchronized (this) {
			if ((state == State.STARTING || state == State.READY || state == State.STOPPING)
					&& (!lockHealthy() || !persistentOwnershipHealthy())) {
				markLost();
			}
		}
	}

	boolean beginShutdown(long deadlineNanos) {
		permitsClosed = true;
		Lock permit = executionPermits.writeLock();
		if (!tryAcquire(permit, deadlineNanos)) {
			log.warn("Shutdown deadline elapsed while waiting for local execution permits");
			return false;
		}
		try {
			synchronized (this) {
				if (state == State.READY) {
					state = State.STOPPING;
				}
			}
			return true;
		}
		finally {
			permit.unlock();
		}
	}

	boolean completeShutdown(boolean workersDrained, long deadlineNanos) {
		permitsClosed = true;
		Lock permit = executionPermits.writeLock();
		if (!tryAcquire(permit, deadlineNanos)) {
			log.warn("Shutdown deadline elapsed before ownership release");
			return false;
		}
		try {
			synchronized (this) {
				if (deadlineNanos - System.nanoTime() <= 0) {
					log.warn("Shutdown deadline elapsed before ownership release");
					return false;
				}
				return completeShutdownWhilePermitsClosed(workersDrained);
			}
		}
		finally {
			permit.unlock();
		}
	}

	private boolean tryAcquire(Lock permit, long deadlineNanos) {
		long remainingNanos = deadlineNanos - System.nanoTime();
		try {
			return remainingNanos > 0
					? permit.tryLock(remainingNanos, TimeUnit.NANOSECONDS)
					: permit.tryLock();
		}
		catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	private boolean completeShutdownWhilePermitsClosed(boolean workersDrained) {
		if (!enabled) {
			state = State.CLOSED;
			permitsClosed = true;
			return true;
		}
		if (state != State.READY && state != State.STOPPING) {
			closeLockConnection();
			return false;
		}
		try {
			if (!workersDrained || !lockHealthy() || occupancy.hasUnfinishedRuns(lockConnection, instanceId)
					|| !occupancy.clearOwned(lockConnection, instanceId)) {
				markLost();
				return false;
			}
			state = State.CLOSED;
			permitsClosed = true;
			closeLockConnection();
			return true;
		}
		catch (SQLException | RuntimeException exception) {
			log.error("Unable to confirm normal shutdown ownership release", exception);
			markLost();
			return false;
		}
	}

	UUID instanceId() {
		return instanceId;
	}

	boolean persistentOwnershipRequired() {
		return enabled;
	}

	boolean isReady() {
		synchronized (this) {
			return state == State.READY && !permitsClosed
					&& (!enabled || (lockHealthy() && persistentOwnershipHealthy()));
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

	private void requirePersistentOwnership() {
		if (!lockHealthy()) {
			markLost();
			throw new IllegalStateException("Single-instance advisory lock was lost during startup");
		}
		try {
			occupancy.assertOwned(lockConnection, instanceId);
		}
		catch (RuntimeException exception) {
			markLost();
			throw exception;
		}
	}

	private boolean persistentOwnershipHealthy() {
		synchronized (lockConnectionMonitor) {
			try {
				occupancy.assertOwned(lockConnection, instanceId);
				return true;
			}
			catch (RuntimeException exception) {
				return false;
			}
		}
	}

	private boolean lockHealthy() {
		synchronized (lockConnectionMonitor) {
			try {
				return lockConnection != null && !lockConnection.isClosed() && lockConnection.isValid(2);
			}
			catch (SQLException exception) {
				return false;
			}
		}
	}

	private void markLost() {
		permitsClosed = true;
		synchronized (this) {
			if (state != State.LOST) {
				log.error("Single-instance runtime lock was lost; new dispatch is disabled");
			}
			state = State.LOST;
			closeLockConnection();
		}
	}

	@PreDestroy
	synchronized void close() {
		permitsClosed = true;
		closeLockConnection();
		if (state != State.CLOSED && state != State.LOST) {
			state = State.LOST;
		}
	}

	private void closeLockConnection() {
		synchronized (lockConnectionMonitor) {
			if (lockConnection == null) {
				return;
			}
			try {
				lockConnection.close();
			}
			catch (SQLException exception) {
				if (state == State.LOST) {
					log.debug("Single-instance lock connection was already terminated", exception);
				}
				else {
					log.warn("Unable to close the single-instance lock connection", exception);
				}
			}
			finally {
				lockConnection = null;
			}
		}
	}
}
