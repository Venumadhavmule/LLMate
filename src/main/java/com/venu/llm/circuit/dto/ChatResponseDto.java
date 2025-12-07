package com.venu.llm.circuit.dto;

import com.venu.llm.circuit.enums.LlmProviderEnum;

import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class ChatResponseDto {

	private LlmProviderEnum provider;

	private String model;

	private String content;

	// simple metadata – you can extend this
	private long latencyMs;

	private String requestId;
}
