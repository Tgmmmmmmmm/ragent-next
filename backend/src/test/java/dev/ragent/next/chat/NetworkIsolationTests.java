package dev.ragent.next.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "RAGENT_CANARY_URL", matches = ".+")
class NetworkIsolationTests {

	private final HttpClient client = HttpClient.newBuilder()
		.connectTimeout(Duration.ofSeconds(2))
		.build();

	@Test
	void isolatedTestProcessCannotReachControlledCanary() {
		HttpRequest request = HttpRequest.newBuilder(URI.create(System.getenv("RAGENT_CANARY_URL")))
			.timeout(Duration.ofSeconds(3))
			.GET()
			.build();

		assertThatThrownBy(() -> client.send(request, HttpResponse.BodyHandlers.ofString()))
			.isInstanceOf(IOException.class);
	}

	@Test
	void isolatedTestProcessCanReachLocalFakeApp() throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create(System.getenv("RAGENT_APP_URL") + "/api/chat/nonce"))
			.timeout(Duration.ofSeconds(5))
			.GET()
			.build();

		HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.body()).contains("X-XSRF-TOKEN");
	}

}
