package com.venu.llm.circuit.enums;

import lombok.Getter;

@Getter
public enum GeminiModelEnum {

	GEMINI_20_FLASH("gemini-2.0-flash"),

	GEMINI_20_FLASH_LITE("gemini-2.0-flash-lite"),

	GEMINI_15_FLASH("gemini-1.5-flash");

	private final String modelName;

	GeminiModelEnum(String modelName) {
		this.modelName = modelName;
	}

	public static GeminiModelEnum fromStringOrDefault(String value, GeminiModelEnum defaultModel) {

		if (value == null || value.isBlank()) {
			return defaultModel;
		}

		for (GeminiModelEnum m : values()) {
			if (m.name().equals(value) || m.modelName.equalsIgnoreCase(value)) {
				return m;
			}
		}
		
		return defaultModel;
	}
}
