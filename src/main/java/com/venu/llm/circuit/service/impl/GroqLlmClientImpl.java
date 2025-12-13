package com.venu.llm.circuit.service.impl;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;


import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;


import com.venu.llm.circuit.enums.GroqModelEnum;
import com.venu.llm.circuit.enums.LlmProviderEnum;
import com.venu.llm.circuit.exception.InvalidModelException;
import com.venu.llm.circuit.exception.LlmInvocationException;
import com.venu.llm.circuit.model.LlmPromptRequest;
import com.venu.llm.circuit.model.LlmPromptResponse;
import com.venu.llm.circuit.service.ChatMemoryService;
import com.venu.llm.circuit.service.LlmClient;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class GroqLlmClientImpl implements LlmClient {

	private final ChatClient chatClient;
	private final GroqModelEnum defaultModel;
	private final ChatMemoryService memoryService;

	public GroqLlmClientImpl(ChatClient chatClient, ChatMemoryService memoryService,
			@Value("${llm.gateway.default-groq-model:GROQ_LLAMA3_70B}") String defaultModelName) {
		this.chatClient = chatClient;
		this.memoryService = memoryService;
		this.defaultModel = Optional.ofNullable(GroqModelEnum.fromAny(defaultModelName))
				.orElseThrow(() -> new IllegalStateException("Invalid Groq Model"));

	}

	@Override
	public LlmProviderEnum provider() {
		return LlmProviderEnum.GROQ;
	}

	@Override
	public LlmPromptResponse chat(LlmPromptRequest request) {

		long start = System.currentTimeMillis();

		GroqModelEnum resolvedModel = resolveModel(request.getModel());

		String conversationId = request.getConversationId();

		try {
			List<String> conversation = new ArrayList<>();

			if (conversationId != null) {
				memoryService.getHistory(conversationId)
						.forEach(m -> conversation.add(m.getRole() + ": " + m.getContent()));
			}

			conversation.add("user: " + request.getPrompt());

			OpenAiChatOptions options = OpenAiChatOptions.builder().model(resolvedModel.getModelName()).temperature(0.2)
					.build();

			ChatResponse response = chatClient.prompt(conversation.toString()).options(options).call().chatResponse();

			String content = response.getResult().getOutput().getText();

			if (conversationId != null) {
				memoryService.appendMessage(conversationId, "user", request.getPrompt());
				memoryService.appendMessage(conversationId, "assistant", content);
			}

			return LlmPromptResponse.builder().provider(LlmProviderEnum.GROQ).model(resolvedModel.getModelName())
					.content(content).latencyMs(System.currentTimeMillis() - start)
					.requestId(response.getMetadata().getId()).conversationId(conversationId).build();

		} catch (Exception ex) {
			throw new LlmInvocationException("Failed to invoke Groq model " + resolvedModel.getModelName(), ex);
		}

	}

	private GroqModelEnum resolveModel(String modelName) {
		if (modelName == null || modelName.isBlank())
			return defaultModel;

		GroqModelEnum m = GroqModelEnum.fromAny(modelName);
		if (m == null)
			throw new InvalidModelException(modelName);

		return m;
	}

}
