package dev.ragent.next;

import java.util.Arrays;
import java.util.Map;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;

@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
@ConfigurationPropertiesScan
public class RagentNextApplication {

	public static void main(String[] args) {
		SpringApplication application = new SpringApplication(RagentNextApplication.class);
		if (Arrays.stream(args).anyMatch(argument -> argument.startsWith("--app.maintenance.command=")
				&& !argument.equals("--app.maintenance.command="))) {
			application.setWebApplicationType(WebApplicationType.NONE);
			application.setDefaultProperties(Map.of("spring.flyway.enabled", "false"));
		}
		application.run(args);
	}

}
