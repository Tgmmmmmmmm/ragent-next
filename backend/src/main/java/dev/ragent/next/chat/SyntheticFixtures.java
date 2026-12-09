package dev.ragent.next.chat;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class SyntheticFixtures {

	private static final Map<String, Fixture> FIXTURES = fixtures();

	private SyntheticFixtures() {
	}

	static List<ChatFixture> publicViews(Set<String> allowedIds) {
		return FIXTURES.values()
			.stream()
			.filter(fixture -> allowedIds.contains(fixture.id()))
			.map(fixture -> new ChatFixture(fixture.id(), fixture.label()))
			.toList();
	}

	static String prompt(String id, Set<String> allowedIds) {
		if (!allowedIds.contains(id)) {
			throw ChatApiException.badRequest("invalid_fixture", "The selected synthetic fixture is not approved.");
		}
		Fixture fixture = FIXTURES.get(id);
		if (fixture == null) {
			throw ChatApiException.badRequest("invalid_fixture", "The selected synthetic fixture is not approved.");
		}
		return fixture.prompt();
	}

	static boolean isApproved(String id) {
		return FIXTURES.containsKey(id);
	}

	private static Map<String, Fixture> fixtures() {
		Map<String, Fixture> fixtures = new LinkedHashMap<>();
		fixtures.put("project-summary", new Fixture("project-summary",
				"Explain the purpose of a local-first Minimal Chat.",
				"Explain in two short sentences why a local-first AI platform uses a Minimal Chat."));
		fixtures.put("synthetic-follow-up", new Fixture("synthetic-follow-up",
				"Ask for one synthetic follow-up.",
				"Suggest one synthetic follow-up question for testing a temporary local conversation."));
		return Collections.unmodifiableMap(fixtures);
	}

	private record Fixture(String id, String label, String prompt) {
	}
}
