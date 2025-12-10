package com.venu.llm.circuit.service.impl;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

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

    public GeminiLlmClient(
            ChatClient.Builder chatClientBuilder,
            ChatClientBuilderConfigurer chatClientBuilderConfigurer,
            @Value("${llm.gateway.default-gemini-model:GEMINI_25_FLASH}") String defaultModelName) {

        this.chatClient = chatClientBuilderConfigurer.configure(chatClientBuilder).build();
        this.defaultModel = Optional.ofNullable(GeminiModelEnum.fromAny(defaultModelName))
                .orElseThrow(() -> new IllegalStateException("Invalid default Gemini model: " + defaultModelName));
        
        log.info("GeminiLlmClient initialized with default model: {}", this.defaultModel.getModelName());
    }

    @Override
    public LlmProviderEnum provider() {
        return LlmProviderEnum.GEMINI;
    }

    @Override
    public LlmPromptResponse chat(LlmPromptRequest request) {
        long startTime = System.currentTimeMillis();

        // Resolve model: request override > default
        GeminiModelEnum resolvedModel = resolveModel(request.getModel());
        log.debug("Using Gemini model: {}", resolvedModel.getModelName());

        try {
            // Build chat options with resolved model
            GoogleGenAiChatOptions options = GoogleGenAiChatOptions.builder()
                    .model(resolvedModel.getModelName())
                    .build();

            // Execute chat request
            ChatResponse chatResponse = chatClient.prompt()
                    .options(options)
                    .user(request.getPrompt())
                    .call()
                    .chatResponse();

            // Extract response content
            String content = extractContent(chatResponse);
            log.info("Gemini response received. Length: {} chars", content != null ? content.length() : 0);

            // Calculate latency
            long latency = System.currentTimeMillis() - startTime;

            // Extract metadata
            MetadataExtraction metadata = extractMetadata(chatResponse);

            // Build and return response
            return LlmPromptResponse.builder()
                    .provider(LlmProviderEnum.GEMINI)
                    .model(resolvedModel.getModelName())
                    .content(content)
                    .latencyMs(latency)
                    .requestId(metadata.requestId)
                    .promptTokens(metadata.promptTokens)
                    .completionTokens(metadata.completionTokens)
                    .totalTokens(metadata.totalTokens)
                    .thoughtsTokens(metadata.thoughtsTokens)
                    .modelVersion(metadata.modelVersion)
                    .build();

        } catch (RateLimitExceededException ex) {
            // Re-throw rate limit exceptions as-is
            log.error("Gemini rate limit exceeded: {}", ex.getMessage());
            throw ex;

        } catch (RestClientResponseException ex) {
            // Handle HTTP errors from Gemini API
            if (ex.getStatusCode().value() == HttpStatus.TOO_MANY_REQUESTS.value()) {
                String msg = String.format("Gemini rate limit exceeded (429). Response: %s", 
                        ex.getResponseBodyAsString());
                log.error(msg);
                throw new RateLimitExceededException(msg);
            }
            
            String msg = String.format("Gemini API error %d: %s", 
                    ex.getStatusCode().value(), 
                    ex.getResponseBodyAsString());
            log.error(msg);
            throw new LlmInvocationException(msg, ex);

        } catch (InvalidModelException ex) {
            // Re-throw model validation exceptions
            log.error("Invalid Gemini model specified: {}", ex.getMessage());
            throw ex;

        } catch (Exception ex) {
            // Catch-all for unexpected errors
            String msg = String.format("Unexpected error invoking Gemini model %s: %s", 
                    resolvedModel.getModelName(), 
                    ex.getMessage());
            log.error(msg, ex);
            throw new LlmInvocationException(msg, ex);
        }
    }

    /**
     * Resolves the model to use for the request
     */
    private GeminiModelEnum resolveModel(String requestedModel) {
        if (requestedModel == null || requestedModel.isBlank()) {
            return defaultModel;
        }

        GeminiModelEnum model = GeminiModelEnum.fromAny(requestedModel);
        if (model == null) {
            throw new InvalidModelException(requestedModel);
        }

        return model;
    }

    /**
     * Extracts content from chat response
     */
    private String extractContent(ChatResponse chatResponse) {
        if (chatResponse == null || chatResponse.getResult() == null) {
            log.warn("Received null or empty chat response");
            return "";
        }

        if (chatResponse.getResult().getOutput() == null) {
            log.warn("Chat response output is null");
            return "";
        }

        return chatResponse.getResult().getOutput().getText();
    }

    /**
     * Extracts all metadata from chat response
     */
    private MetadataExtraction extractMetadata(ChatResponse chatResponse) {
        MetadataExtraction extraction = new MetadataExtraction();

        if (chatResponse == null) {
            log.warn("Cannot extract metadata from null chat response");
            return extraction;
        }

        ChatResponseMetadata metadata = chatResponse.getMetadata();
        if (metadata == null) {
            log.debug("No metadata available in chat response");
            return extraction;
        }

        // Extract request ID - Gemini may not provide one, so generate fallback
        extraction.requestId = extractRequestId(metadata);

        // Extract usage metadata
        extractUsageMetadata(metadata, extraction);

        // Extract model version
        extraction.modelVersion = extractModelVersion(metadata);

        log.debug("Extracted metadata - RequestId: {}, Tokens: {}/{}/{}, ModelVersion: {}", 
                extraction.requestId, 
                extraction.promptTokens, 
                extraction.completionTokens, 
                extraction.totalTokens,
                extraction.modelVersion);

        return extraction;
    }

    /**
     * Extracts or generates request ID
     */
    private String extractRequestId(ChatResponseMetadata metadata) {
        // Try to get ID from metadata
        String id = metadata.getId();
        if (id != null && !id.isBlank()) {
            return id;
        }

        // Try alternative metadata fields that might contain an ID
        Object requestIdObj = metadata.get("requestId");
        if (requestIdObj != null) {
            String reqId = requestIdObj.toString();
            if (!reqId.isBlank()) {
                return reqId;
            }
        }

        // Gemini doesn't always provide a request ID, so generate one
        String generatedId = "gemini-" + UUID.randomUUID().toString();
        log.debug("No request ID in metadata, generated: {}", generatedId);
        return generatedId;
    }

    /**
     * Extracts usage metadata (token counts)
     */
    private void extractUsageMetadata(ChatResponseMetadata metadata, MetadataExtraction extraction) {
        // Try to get usage metadata
        Object usageObj = metadata.get("usageMetadata");
        if (usageObj instanceof Map<?, ?> usageMap) {
            extraction.promptTokens = extractIntegerValue(usageMap, "promptTokenCount");
            extraction.completionTokens = extractIntegerValue(usageMap, "candidatesTokenCount");
            extraction.totalTokens = extractIntegerValue(usageMap, "totalTokenCount");
            extraction.thoughtsTokens = extractIntegerValue(usageMap, "thoughtsTokenCount");
            return;
        }

        // Try alternative structure - Spring AI might expose usage differently
        if (metadata.getUsage() != null) {
            extraction.promptTokens = toInteger(metadata.getUsage().getPromptTokens());
            extraction.completionTokens = toInteger(metadata.getUsage().getTotalTokens());
            extraction.totalTokens = toInteger(metadata.getUsage().getTotalTokens());
        }
    }

    /**
     * Extracts integer value from a map
     */
    private Integer extractIntegerValue(Map<?, ?> map, String key) {
        Object value = map.get(key);
        return toInteger(value);
    }

    /**
     * Extracts model version from metadata
     */
    private String extractModelVersion(ChatResponseMetadata metadata) {
        // Try direct modelVersion field
        Object versionObj = metadata.get("modelVersion");
        if (versionObj instanceof String version && !version.isBlank()) {
            return version;
        }

        // Try alternative fields
        Object modelObj = metadata.get("model");
        if (modelObj instanceof String model && !model.isBlank()) {
            return model;
        }

        return null;
    }

    /**
     * Safely converts various types to Integer
     */
    private Integer toInteger(Object value) {
        if (value == null) {
            return null;
        }

        if (value instanceof Integer integer) {
            return integer;
        }

        if (value instanceof Long longValue) {
            return longValue.intValue();
        }

        if (value instanceof Number number) {
            return number.intValue();
        }

        if (value instanceof String stringValue) {
            try {
                return Integer.parseInt(stringValue.trim());
            } catch (NumberFormatException e) {
                log.debug("Could not parse '{}' as integer", stringValue);
                return null;
            }
        }

        log.debug("Unexpected type for integer conversion: {}", value.getClass());
        return null;
    }

    /**
     * Internal class to hold extracted metadata
     */
    private static class MetadataExtraction {
        String requestId;
        Integer promptTokens;
        Integer completionTokens;
        Integer totalTokens;
        Integer thoughtsTokens;
        String modelVersion;
    }
}