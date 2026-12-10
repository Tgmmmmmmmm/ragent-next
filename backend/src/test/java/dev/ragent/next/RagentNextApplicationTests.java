package dev.ragent.next;

import dev.ragent.next.chat.PostgresTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
class RagentNextApplicationTests {

	@DynamicPropertySource
	static void databaseProperties(DynamicPropertyRegistry registry) {
		PostgresTestSupport.register(registry);
	}

	@Test
	void contextLoads() {
	}

}
