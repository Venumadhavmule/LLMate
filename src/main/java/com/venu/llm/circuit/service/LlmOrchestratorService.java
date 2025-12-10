package com.venu.llm.circuit.service;

import org.springframework.stereotype.Service;

import com.venu.llm.circuit.dto.ChatRequestDto;
import com.venu.llm.circuit.dto.ChatResponseDto;
import com.venu.llm.circuit.mapper.ChatMapper;
import com.venu.llm.circuit.model.LlmPromptRequest;
import com.venu.llm.circuit.model.LlmPromptResponse;

@Service
public class LlmOrchestratorService {

	private final LlmClientFactory llmClientFactory;
	private final ChatMapper chatMapper;

	public LlmOrchestratorService(LlmClientFactory llmClientFactory, ChatMapper chatMapper) {
		this.llmClientFactory = llmClientFactory;
		this.chatMapper = chatMapper;
	}

	public ChatResponseDto handleChat(ChatRequestDto requestDto) {
		
	    LlmPromptRequest llmRequest = chatMapper.toLlmPromptRequest(requestDto);

	    LlmClient client = llmClientFactory.getClient(llmRequest.getProvider());
	    
	    LlmPromptResponse llmResponse = client.chat(llmRequest);

	    return ChatResponseDto.builder()
	            .provider(llmResponse.getProvider().name())
	            .model(llmResponse.getModel())
	            .content(llmResponse.getContent())
	            .latencyMs(llmResponse.getLatencyMs())
	            .requestId(llmResponse.getRequestId())
	            .promptTokens(llmResponse.getPromptTokens())
	            .completionTokens(llmResponse.getCompletionTokens())
	            .totalTokens(llmResponse.getTotalTokens())
	            .thoughtsTokens(llmResponse.getThoughtsTokens())
	            .modelVersion(llmResponse.getModelVersion())
	            .build();
	}

}
