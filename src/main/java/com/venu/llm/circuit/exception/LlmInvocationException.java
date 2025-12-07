package com.venu.llm.circuit.exception;

import com.venu.llm.circuit.enums.ErrorCodeEnum;

@SuppressWarnings("serial")
public class LlmInvocationException extends AppException {

	public LlmInvocationException(String message, Throwable cause){
		super(ErrorCodeEnum.DOWNSTREAM_ERROR,message, cause);
	}
}
