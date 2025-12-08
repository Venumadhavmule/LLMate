package com.venu.llm.circuit.exception;

// Fix: Extend RuntimeException so you don't need to add 'throws' to your Interface signatures
public class RateLimitExceededException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	public RateLimitExceededException(String message) {
		super(message);
	}
}