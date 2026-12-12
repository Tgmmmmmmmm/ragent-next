package dev.ragent.next.chat;

import java.math.BigDecimal;
import java.net.URI;
import java.time.LocalDate;

final class ProductLiveContract {

	static final String PROVIDER_HOST = "api.deepseek.com";
	static final String API_BASE_URL = "https://api.deepseek.com";
	static final URI CHAT_COMPLETIONS_URI = URI.create("https://api.deepseek.com/chat/completions");
	static final String MODEL = "deepseek-flash";
	static final String ENVIRONMENT = "PRODUCT";
	static final String DATA_POLICY = "PRODUCT_NON_SENSITIVE";
	static final String PRODUCT_BUDGET_SCOPE = "product-global";
	static final String EGRESS_MODE = "compose-restricted-tls";

	// DeepSeek official peak cache-hit input is USD 0.006/M tokens,
	// cache-miss input USD 0.30/M and output USD 1.20/M at verification time.
	static final BigDecimal PEAK_CACHE_HIT_INPUT_USD_PER_TOKEN = new BigDecimal("0.000000006");
	static final BigDecimal PEAK_CACHE_MISS_INPUT_USD_PER_TOKEN = new BigDecimal("0.0000003");
	static final BigDecimal PEAK_OUTPUT_USD_PER_TOKEN = new BigDecimal("0.0000012");

	static final LocalDate RATE_VERIFIED_ON = LocalDate.of(2026, 12, 11);
	static final String RATE_SOURCE =
			"https://api-docs.deepseek.com/quick_start/pricing/ "
					+ "and https://api-docs.deepseek.com/api/create-chat-completion/";

	private ProductLiveContract() {
	}
}
