package dev.ragent.next.chat;

import org.springframework.jdbc.core.simple.JdbcClient;

final class ChatDatabase {

	static final long ADMISSION_LOCK_KEY = 0x524147454E54L;
	static final long INSTANCE_LOCK_KEY = 0x524147454E4953L;

	private ChatDatabase() {
	}

	static void lockAdmission(JdbcClient jdbc) {
		jdbc.sql("select pg_advisory_xact_lock(:key)")
			.param("key", ADMISSION_LOCK_KEY)
			.query((rs, row) -> 0)
			.single();
	}

	static void lockAccount(JdbcClient jdbc, java.util.UUID accountId) {
		jdbc.sql("select id from account where id = :accountId for update")
			.param("accountId", accountId)
			.query(java.util.UUID.class)
			.optional();
	}

}
