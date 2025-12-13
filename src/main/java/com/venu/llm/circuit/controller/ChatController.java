package com.venu.llm.circuit.controller;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.checkerframework.checker.index.qual.SameLen;
import org.modelmapper.ModelMapper;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.service.annotation.DeleteExchange;

import com.venu.llm.circuit.dto.ChatRequestDto;
import com.venu.llm.circuit.dto.ChatResponseDto;
import com.venu.llm.circuit.dto.MemoryMessageDTO;
import com.venu.llm.circuit.service.ChatMemoryService;
import com.venu.llm.circuit.service.LlmOrchestratorService;

import io.micrometer.core.ipc.http.HttpSender.Response;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;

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

/**
 * Best Combination:
 * 
 * Gemini (already integrated) - Google's offering Groq - For speed with
 * Llama/Mixtral models Hugging Face - For model variety and experimentation
 * Ollama - For local/offline capability
 */

@RestController
@RequestMapping("/api/v1/llm")
@Slf4j
public class ChatController {

	private final ModelMapper modelMapper;

	private final LlmOrchestratorService llmOrchestratorService;
	private final ChatMemoryService memoryService;

	public ChatController(LlmOrchestratorService llmOrchestratorService, ChatMemoryService memoryService,
			ModelMapper modelMapper) {
		this.llmOrchestratorService = llmOrchestratorService;
		this.memoryService = memoryService;
		this.modelMapper = modelMapper;
	}

	// Create conversation
	@PostMapping("/conversation")
	public ResponseEntity<Map<String, String>> createConversation() {
		String id = UUID.randomUUID().toString();
		memoryService.clear(id);

		log.info("Conversation Created for ConversationId: {}", id);

		return ResponseEntity.ok(Map.of("conversationId", id));
	}

	// Clear conversation
	@DeleteMapping("/conversation/{id}")
	public ResponseEntity<String> clearConversation(@PathVariable String id) {
		memoryService.clear(id);
		log.info("Conversation cleared for ConversationId: " + id);
		return ResponseEntity.ok("Conversation cleared for conversation Id: "+id);
	}
	
	@GetMapping("/conversation/{id}")
	public ResponseEntity<List<MemoryMessageDTO>> getHistory(@PathVariable String id){
		return ResponseEntity.ok(memoryService.getHistory(id));
	}

	// Chat with LLM using memory
	@PostMapping("/chat")
	public ResponseEntity<ChatResponseDto> chat(@Valid @RequestBody ChatRequestDto requestDto) {
		ChatResponseDto response = llmOrchestratorService.handleChat(requestDto);
		return ResponseEntity.ok(response);
	}

}
