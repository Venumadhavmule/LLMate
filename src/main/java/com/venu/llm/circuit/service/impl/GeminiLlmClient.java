package com.venu.llm.circuit.service.impl;

import java.util.Map;
import java.util.Optional;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientBuilderConfigurer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientResponseException;

import com.venu.llm.circuit.enums.GeminiModelEnum;
import com.venu.llm.circuit.enums.LlmProviderEnum;
import com.venu.llm.circuit.exception.InvalidModelException;
import com.venu.llm.circuit.exception.LlmInvocationException;
import com.venu.llm.circuit.exception.RateLimitExceededException;
import com.venu.llm.circuit.model.LlmPromptRequest;
import com.venu.llm.circuit.model.LlmPromptResponse;
import com.venu.llm.circuit.service.LlmClient;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class GeminiLlmClient implements LlmClient {

	private final ChatClient chatClient;
	private final GeminiModelEnum defaultModel;

	public GeminiLlmClient(ChatClient.Builder chatClientBuilder,
			ChatClientBuilderConfigurer chatClientBuilderConfigurer,
			@Value("${llm.gateway.default-gemini-model:GEMINI_25_FLASH}") String defaultModelName) {

		this.chatClient = chatClientBuilderConfigurer.configure(chatClientBuilder).build();
		this.defaultModel = Optional.ofNullable(GeminiModelEnum.fromAny(defaultModelName))
				.orElseThrow(() -> new IllegalStateException("Invalid default Gemini model: " + defaultModelName));
	}

	@Override
	public LlmProviderEnum provider() {
		return LlmProviderEnum.GEMINI;
	}

	@Override
	public LlmPromptResponse chat(LlmPromptRequest request) {
		long start = System.currentTimeMillis();

		// Resolve model: request override > default; fail fast if invalid
		GeminiModelEnum resolvedModel;
		if (request.getModel() == null || request.getModel().isBlank()) {
			resolvedModel = defaultModel;
		} else {
			resolvedModel = GeminiModelEnum.fromAny(request.getModel());
			if (resolvedModel == null) {
				throw new InvalidModelException(request.getModel());
			}
		}

		try {
			GoogleGenAiChatOptions options = GoogleGenAiChatOptions.builder().model(resolvedModel.getModelName())
					.build();

			ChatResponse chatResponse = chatClient.prompt().options(options).user(request.getPrompt()).call()
					.chatResponse();

			String content = chatResponse.getResult().getOutput().getText();
			log.info("Gemini response: {}", content);

			long latency = System.currentTimeMillis() - start;
			String requestId = chatResponse.getMetadata().getId();

			// Extract usage + modelVersion from metadata if present
			Integer promptTokens = null;
			Integer completionTokens = null;
			Integer totalTokens = null;
			Integer thoughtsTokens = null;
			String modelVersion = null;

			ChatResponseMetadata metadata = chatResponse.getMetadata();
			if (metadata != null) {
				Object usageObj = metadata.get("usageMetadata");
				if (usageObj instanceof Map<?, ?> usageMap) {
					promptTokens = toInt(usageMap.get("promptTokenCount"));
					completionTokens = toInt(usageMap.get("candidatesTokenCount"));
					totalTokens = toInt(usageMap.get("totalTokenCount"));
					thoughtsTokens = toInt(usageMap.get("thoughtsTokenCount"));
				}
				Object mv = metadata.get("modelVersion");
				if (mv instanceof String s) {
					modelVersion = s;
				}
			}

			return LlmPromptResponse.builder().provider(LlmProviderEnum.GEMINI).model(resolvedModel.getModelName())
					.content(content).latencyMs(latency).requestId(requestId).promptTokens(promptTokens)
					.completionTokens(completionTokens).totalTokens(totalTokens).thoughtsTokens(thoughtsTokens)
					.modelVersion(modelVersion).build();

    } catch (RestClientResponseException ex) {
        // Surface rate limit explicitly
        if (ex.getRawStatusCode() == HttpStatus.TOO_MANY_REQUESTS.value()) {
            String msg = "Gemini rate limit hit (429). Body: " + ex.getResponseBodyAsString();
            // This now works because RateLimitExceededException is a RuntimeException
            throw new RateLimitExceededException(msg);
        }
        String msg = "Gemini API error " + ex.getRawStatusCode() + ". Body: " + ex.getResponseBodyAsString();
        throw new LlmInvocationException(msg, ex);

    } catch (RateLimitExceededException ex) {
        // IMPORTANT: Catch your specific runtime exception here and re-throw it
        // so it doesn't get caught by the generic Exception block below.
        throw ex; 
        
    } catch (Exception ex) {
        throw new LlmInvocationException("Failed to invoke Gemini model: " + ex.getMessage(), ex);
    }
	}

	private Integer toInt(Object value) {
		if (value == null)
			return null;
		if (value instanceof Integer i)
			return i;
		if (value instanceof Number n)
			return n.intValue();
		try {
			return Integer.parseInt(value.toString());
		} catch (NumberFormatException e) {
			return null;
		}
	}
}
