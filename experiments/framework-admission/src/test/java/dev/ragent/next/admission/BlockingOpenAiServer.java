package dev.ragent.next.admission;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

final class BlockingOpenAiServer implements AutoCloseable {

	private final ServerSocket serverSocket;
	private final CountDownLatch requestCounted = new CountDownLatch(1);
	private final CountDownLatch clientClosed = new CountDownLatch(1);
	private final AtomicReference<Socket> clientSocket = new AtomicReference<>();
	private final Thread serverThread;

	private BlockingOpenAiServer(List<String> events) throws IOException {
		serverSocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
		serverThread = Thread.ofPlatform().name("blocking-openai-stub").daemon().start(() -> serve(events));
	}

	static BlockingOpenAiServer start(List<String> events) throws IOException {
		return new BlockingOpenAiServer(events);
	}

	String baseUrl() {
		return "http://127.0.0.1:" + serverSocket.getLocalPort();
	}

	boolean awaitRequest() throws InterruptedException {
		return requestCounted.await(5, TimeUnit.SECONDS);
	}

	boolean awaitClientClosed() throws InterruptedException {
		return clientClosed.await(5, TimeUnit.SECONDS);
	}

	private void serve(List<String> events) {
		try (Socket socket = serverSocket.accept()) {
			clientSocket.set(socket);
			readRequest(socket.getInputStream());
			requestCounted.countDown();
			OutputStream output = socket.getOutputStream();
			output.write(("HTTP/1.1 200 OK\r\n"
					+ "Content-Type: text/event-stream\r\n"
					+ "Transfer-Encoding: chunked\r\n"
					+ "\r\n").getBytes(StandardCharsets.US_ASCII));
			output.flush();
			for (String event : events) {
				writeChunk(output, ("data: " + event + "\n\n").getBytes(StandardCharsets.UTF_8));
			}
			if (socket.getInputStream().read() == -1) {
				clientClosed.countDown();
			}
		}
		catch (IOException exception) {
			clientClosed.countDown();
		}
	}

	private static void readRequest(InputStream input) throws IOException {
		String contentLengthHeader = null;
		String line;
		while (!(line = readLine(input)).isEmpty()) {
			if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
				contentLengthHeader = line.substring(line.indexOf(':') + 1).trim();
			}
		}
		if (contentLengthHeader != null) {
			input.readNBytes(Integer.parseInt(contentLengthHeader));
		}
	}

	private static String readLine(InputStream input) throws IOException {
		ByteArrayOutputStream line = new ByteArrayOutputStream();
		int value;
		while ((value = input.read()) != -1 && value != '\n') {
			if (value != '\r') {
				line.write(value);
			}
		}
		if (value == -1 && line.size() == 0) {
			throw new IOException("client closed before request headers");
		}
		return line.toString(StandardCharsets.US_ASCII);
	}

	private static void writeChunk(OutputStream output, byte[] data) throws IOException {
		output.write((Integer.toHexString(data.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
		output.write(data);
		output.write("\r\n".getBytes(StandardCharsets.US_ASCII));
		output.flush();
	}

	@Override
	public void close() {
		Socket socket = clientSocket.get();
		if (socket != null) {
			try {
				socket.close();
			}
			catch (IOException exception) {
				// Best-effort test cleanup.
			}
		}
		try {
			serverSocket.close();
		}
		catch (IOException exception) {
			// Best-effort test cleanup.
		}
		try {
			serverThread.join(1000);
		}
		catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
		}
	}
}
