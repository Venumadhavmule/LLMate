package com.venu.llm.circuit.model;

import com.venu.llm.circuit.enums.LlmProviderEnum;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.RequiredArgsConstructor;

@Data
@Builder
@AllArgsConstructor
@RequiredArgsConstructor
public class LlmPromptRequest {

	private LlmProviderEnum provider;

	private String prompt;

	private String model;
	
	private String conversationId;
}
