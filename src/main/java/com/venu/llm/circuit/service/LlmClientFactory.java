package com.venu.llm.circuit.service;

import com.venu.llm.circuit.enums.LlmProviderEnum;

public interface LlmClientFactory {
	
	LlmClient getClient(LlmProviderEnum provider);
}
