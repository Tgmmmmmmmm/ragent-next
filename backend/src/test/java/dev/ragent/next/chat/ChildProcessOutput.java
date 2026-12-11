package dev.ragent.next.chat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

final class ChildProcessOutput implements AutoCloseable {

	private static final int MAX_CAPTURED_CHARS = 512 * 1024;
	private static final int MAX_QUEUED_LINES = 4096;

	private final BlockingQueue<String> lines = new LinkedBlockingQueue<>(MAX_QUEUED_LINES);
	private final StringBuilder output = new StringBuilder();
	private final CountDownLatch complete = new CountDownLatch(1);
	private final Thread reader;
	private volatile IOException failure;

	ChildProcessOutput(Process process) {
		reader = new Thread(() -> collect(process.getInputStream()),
				"startup-child-" + process.pid());
		reader.setDaemon(true);
		reader.start();
	}

	private void collect(java.io.InputStream stream) {
		try (BufferedReader buffered = new BufferedReader(
				new InputStreamReader(stream, StandardCharsets.UTF_8))) {
			String line;
			while ((line = buffered.readLine()) != null) {
				synchronized (output) {
					int remaining = MAX_CAPTURED_CHARS - output.length();
					if (remaining > 0) {
						String captured = line.length() <= remaining ? line
								: line.substring(0, remaining);
						output.append(captured);
						if (captured.length() == line.length()) {
							output.append(System.lineSeparator());
						}
					}
				}
				lines.offer(line);
			}
		}
		catch (IOException exception) {
			failure = exception;
		}
		finally {
			complete.countDown();
		}
	}

	String poll(Duration timeout) throws InterruptedException {
		return lines.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
	}

	void awaitComplete(Duration timeout) throws InterruptedException {
		complete.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
	}

	String snapshot() {
		synchronized (output) {
			return output.toString();
		}
	}

	IOException failure() {
		return failure;
	}

	@Override
	public void close() {
		reader.interrupt();
	}
}
