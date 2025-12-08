package com.venu.llm.circuit.exception;

import com.venu.llm.circuit.enums.ErrorCodeEnum;

public class InvalidModelException extends AppException {

    /**
	 * 
	 */
	private static final long serialVersionUID = 1L;

	public InvalidModelException(String modelName) {
        super(ErrorCodeEnum.INVALID_MODEL, "Unsupported or deprecated model: " + modelName);
    }
}