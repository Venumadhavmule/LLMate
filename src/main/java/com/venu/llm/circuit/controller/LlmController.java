package com.venu.llm.circuit.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import com.venu.llm.circuit.dto.ChatRequestDto;
import com.venu.llm.circuit.dto.ChatResponseDto;
import com.venu.llm.circuit.service.LlmOrchestratorService;

import jakarta.validation.Valid;

/**
 * Handles LLM chat requests.
 * Endpoint:
 * POST /api/v1/llm/chat
 *
 * Example:
 * {
 *   "prompt": "Explain Java records",
 *   "provider": "GEMINI",
 *   "model": "GEMINI_20_FLASH"
 * }
 */

/** Best Combination:

* Gemini (already integrated) - Google's offering
* Groq - For speed with Llama/Mixtral models
* Hugging Face - For model variety and experimentation
* Ollama - For local/offline capability
 */

@RestController
@RequestMapping("/api/v1/llm")
public class LlmController {

    private final LlmOrchestratorService llmOrchestratorService;

    public LlmController(LlmOrchestratorService llmOrchestratorService) {
        this.llmOrchestratorService = llmOrchestratorService;
    }

    @PostMapping("/chat")
    public ResponseEntity<ChatResponseDto> chat(@Valid @RequestBody ChatRequestDto requestDto) {
        return ResponseEntity.ok(llmOrchestratorService.handleChat(requestDto));
    }
}
