package com.venu.llm.circuit.model;

import com.venu.llm.circuit.enums.LlmProviderEnum;

import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class LlmPromptResponse {

	private LlmProviderEnum provider;
	private String model;
	private String content;

	private long latencyMs;
	private String requestId;
	
	private String conversationId;

	// New: usage + modelVersion
	private Integer promptTokens;
	private Integer completionTokens;
	private Integer totalTokens;
	private Integer thoughtsTokens;
	private String modelVersion;
}
