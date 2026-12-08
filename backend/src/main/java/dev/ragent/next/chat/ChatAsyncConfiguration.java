package dev.ragent.next.chat;

import java.time.Clock;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
@EnableScheduling
public class ChatAsyncConfiguration {

	@Bean
	Clock chatClock() {
		return Clock.systemUTC();
	}

	@Bean(name = "fakeChatExecutor")
	ThreadPoolTaskExecutor fakeChatExecutor(ChatProperties properties) {
		ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
		executor.setCorePoolSize(properties.maxConcurrent());
		executor.setMaxPoolSize(properties.maxConcurrent());
		executor.setQueueCapacity(0);
		executor.setThreadNamePrefix("fake-chat-");
		executor.setWaitForTasksToCompleteOnShutdown(false);
		return executor;
	}

}
