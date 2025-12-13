package com.venu.llm.circuit.enums;

import lombok.Getter;

@Getter
public enum GroqModelEnum {

	GROQ_LLAMA3_8B("llama3-8b-8192"),
	GROQ_LLAMA3_70B("llama3-70b-8192"), 
	GROQ_MIXTRAL_8X7B("mixtral-8x7b-32768"),
	GROQ_GEMMA_7B("gemma-7b-it");

	private final String modelName;

	GroqModelEnum(String modelName) {
		this.modelName = modelName;
	}

	public static GroqModelEnum fromAny(String value) {
		if (value == null || value.isBlank())
			return null;

		for (GroqModelEnum m : values()) {
			if (m.name().equalsIgnoreCase(value) || m.modelName.equalsIgnoreCase(value)) {
				return m;
			}
		}
		return null;
	}
}
