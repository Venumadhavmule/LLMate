package com.venu.llm.circuit.model;

import com.venu.llm.circuit.enums.LlmProviderEnum;

import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class LlmPromptRequest {

	private LlmProviderEnum provider;

	private String prompt;

	private String model;
}
