package com.venu.llm.circuit.dto;

import com.venu.llm.circuit.enums.LlmProviderEnum;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

@Data
public class ChatRequestDto {

	@NotBlank
	private String prompt;
	
    // e.g. "GEMINI"
	@NotNull
	private LlmProviderEnum provider;
	
    // optional: overrides default model for that provider; for Gemini, can be:
    // "GEMINI_20_FLASH" or "gemini-2.0-flash"
	private String model;
	
	private String conversationId; 

}
