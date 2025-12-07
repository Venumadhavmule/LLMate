package com.venu.llm.circuit.exception;

import com.venu.llm.circuit.enums.ErrorCodeEnum;

import lombok.Getter;

@Getter
public class AppException extends RuntimeException {

	/**
	 * 
	 */
	private static final long serialVersionUID = 1L;
	private final ErrorCodeEnum errorCode;

	public AppException(ErrorCodeEnum errorCode, String message) {
		super(message);
		this.errorCode = errorCode;
	}

	public AppException(ErrorCodeEnum errorCode, String message, Throwable cause) {
		super(message, cause);
		this.errorCode = errorCode;
	}
}
