package com.venu.llm.circuit.exception;

import com.venu.llm.circuit.enums.ErrorCodeEnum;

public class BadRequestException extends AppException {

	/**
	 * 
	 */
	private static final long serialVersionUID = 1L;

	public BadRequestException(String message) {
		super(ErrorCodeEnum.BAD_REQUEST, message);
	}
}
