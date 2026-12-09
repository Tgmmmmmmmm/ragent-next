package dev.ragent.next.admission;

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
class AdmissionNetworkIsolationTests {

	@Test
	void admissionTestProcessCannotReachControlledCanary() {
		HttpRequest request = HttpRequest.newBuilder(URI.create(System.getenv("RAGENT_CANARY_URL")))
			.timeout(Duration.ofSeconds(3))
			.GET()
			.build();

		assertThatThrownBy(() -> HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(2))
			.build()
			.send(request, HttpResponse.BodyHandlers.ofString())).isInstanceOf(IOException.class);
	}
}
