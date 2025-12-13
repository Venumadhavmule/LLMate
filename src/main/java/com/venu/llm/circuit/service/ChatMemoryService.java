package com.venu.llm.circuit.service;

import java.util.List;

import com.venu.llm.circuit.dto.MemoryMessageDTO;

public interface ChatMemoryService {

	void appendMessage(String conversationId, String role, String message);

	List<MemoryMessageDTO> getHistory(String conversationId);

	void clear(String conversationId);

	boolean exists(String conversationId);
}
