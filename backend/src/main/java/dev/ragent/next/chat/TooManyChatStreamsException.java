package dev.ragent.next.chat;

public class TooManyChatStreamsException extends RuntimeException {

	public TooManyChatStreamsException() {
		super("Too many active chat streams");
	}

}
