package dev.ragent.next.chat;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("!test")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
final class ProductLiveStartupValidator implements ApplicationRunner {

	private final ProductAuthorizationService authorization;
	private final SingleInstanceGuard instanceGuard;

	ProductLiveStartupValidator(ProductAuthorizationService authorization,
			SingleInstanceGuard instanceGuard) {
		this.authorization = authorization;
		this.instanceGuard = instanceGuard;
	}

	@Override
	public void run(ApplicationArguments arguments) {
		instanceGuard.requireReady();
		authorization.requireProductLiveReady();
	}
}
