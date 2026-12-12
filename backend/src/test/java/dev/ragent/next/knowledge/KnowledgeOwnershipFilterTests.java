package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicBoolean;

import dev.ragent.next.lifecycle.RuntimeExecutionGuard;
import dev.ragent.next.lifecycle.RuntimeGuardUnavailableException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class KnowledgeOwnershipFilterTests {

	@Test
	void holdsAndReleasesRuntimePermitAroundApiRequests() throws Exception {
		AtomicBoolean released = new AtomicBoolean();
		KnowledgeOwnershipFilter filter = new KnowledgeOwnershipFilter(new RuntimeExecutionGuard() {
			@Override
			public Permit acquire() {
				return () -> released.set(true);
			}
		});
		MockFilterChain chain = new MockFilterChain();

		filter.doFilter(new MockHttpServletRequest("GET", "/api/knowledge-bases"),
				new MockHttpServletResponse(), chain);

		assertThat(chain.getRequest()).isNotNull();
		assertThat(released).isTrue();
	}

	@Test
	void failsClosedWhenRuntimeOwnershipIsUnavailable() throws Exception {
		KnowledgeOwnershipFilter filter = new KnowledgeOwnershipFilter(new RuntimeExecutionGuard() {
			@Override
			public Permit acquire() {
				throw new RuntimeGuardUnavailableException("Synthetic ownership loss");
			}
		});
		MockHttpServletResponse response = new MockHttpServletResponse();
		MockFilterChain chain = new MockFilterChain();

		filter.doFilter(new MockHttpServletRequest("GET", "/api/knowledge-bases"), response, chain);

		assertThat(response.getStatus()).isEqualTo(503);
		assertThat(response.getContentAsString()).contains("runtime_unavailable");
		assertThat(chain.getRequest()).isNull();
	}
}
