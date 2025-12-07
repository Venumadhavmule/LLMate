package com.venu.llm.circuit.service.impl;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientBuilderConfigurer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.venu.llm.circuit.enums.GeminiModelEnum;
import com.venu.llm.circuit.enums.LlmProviderEnum;
import com.venu.llm.circuit.exception.LlmInvocationException;
import com.venu.llm.circuit.model.LlmPromptRequest;
import com.venu.llm.circuit.model.LlmPromptResponse;
import com.venu.llm.circuit.service.LlmClient;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class GeminiLlmClient implements LlmClient {

	private final ChatClient chatClient;

	private final GeminiModelEnum defaultModel;

	public GeminiLlmClient(ChatClient.Builder chatClient,
			@Value("${llm.gateway.default-gemini-model:GEMINI_20_FLASH}") String defaultModelName,
			ChatClientBuilderConfigurer chatClientBuilderConfigurer) {
		this.chatClient = chatClient.build();
		this.defaultModel = GeminiModelEnum.fromStringOrDefault(defaultModelName, GeminiModelEnum.GEMINI_20_FLASH);
	}

	@Override
	public LlmProviderEnum provider() {
		return LlmProviderEnum.GEMINI;
	}

	@Override
	public LlmPromptResponse chat(LlmPromptRequest request) {
		long start = System.currentTimeMillis();

		GeminiModelEnum model = GeminiModelEnum.fromStringOrDefault(request.getModel(), defaultModel);

		try {
			GoogleGenAiChatOptions options = GoogleGenAiChatOptions.builder().model(model.getModelName()).build();

			ChatResponse chatResponse = chatClient.prompt().user(request.getPrompt()).options(options).call()
					.chatResponse();

			String content = chatResponse.getResult().getOutput().getText();
			log.info("Llm response is: {}", content);

			long latency = System.currentTimeMillis() - start;
			String requestId = chatResponse.getMetadata() != null ? chatResponse.getMetadata().getId() : null;

			return LlmPromptResponse.builder().provider(LlmProviderEnum.GEMINI).model(model.getModelName())
					.content(content).latencyMs(latency).requestId(requestId).build();

		} catch (Exception ex) {
			throw new LlmInvocationException("Failed to invoke Gemini model: " + ex.getMessage(), ex);
		}
	}
}
