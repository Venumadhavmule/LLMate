package com.venu.llm.circuit.service;

import com.venu.llm.circuit.enums.LlmProviderEnum;
import com.venu.llm.circuit.model.LlmPromptRequest;
import com.venu.llm.circuit.model.LlmPromptResponse;

public interface LlmClient {
	
	LlmProviderEnum provider();
	
	LlmPromptResponse chat(LlmPromptRequest request);
}
