package com.venu.llm.circuit.exception;

import com.venu.llm.circuit.enums.ErrorCodeEnum;
import com.venu.llm.circuit.enums.LlmProviderEnum;

@SuppressWarnings("serial")
public class LlmProviderNotSupportedException extends AppException {

	public LlmProviderNotSupportedException(LlmProviderEnum provider) {

		super(ErrorCodeEnum.INVALID_PROVIDER, "LLM Provider not supported: " + provider);
	}
}
