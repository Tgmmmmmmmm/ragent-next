package dev.ragent.next.chat;

public enum RunStatus {

	RUNNING,
	SUCCEEDED,
	CANCELLED,
	FAILED;

	public boolean terminal() {
		return this != RUNNING;
	}

}
