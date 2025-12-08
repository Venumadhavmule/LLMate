package com.venu.llm.circuit.enums;

import lombok.Getter;

@Getter
public enum GeminiModelEnum {

    GEMINI_25_FLASH("gemini-2.5-flash"),
    GEMINI_25_FLASH_LITE("gemini-2.5-flash-lite"),
    GEMINI_25_PRO("gemini-2.5-pro");

    private final String modelName;

    GeminiModelEnum(String modelName) {
        this.modelName = modelName;
    }

    public static GeminiModelEnum fromAny(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        for (GeminiModelEnum m : values()) {
            if (m.name().equalsIgnoreCase(value) ||
                m.modelName.equalsIgnoreCase(value)) {
                return m;
            }
        }
        return null;
    }
}