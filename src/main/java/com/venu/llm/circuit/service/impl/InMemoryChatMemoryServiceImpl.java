package com.venu.llm.circuit.service.impl;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.venu.llm.circuit.dto.MemoryMessageDTO;
import com.venu.llm.circuit.service.ChatMemoryService;

@Service
public class InMemoryChatMemoryServiceImpl implements ChatMemoryService {

	private final ConcurrentHashMap<String, List<MemoryMessageDTO>> memory = new ConcurrentHashMap<>();

	@Value("${llm.memory.max-history-size:10}")
	private int maxHistorySize;

	@Override
	public void appendMessage(String conversationId, String role, String message) {
		if (conversationId == null) {
			return; // no-op
		}

		memory.computeIfAbsent(conversationId, id -> new ArrayList<>());

		List<MemoryMessageDTO> list = memory.get(conversationId);
		list.add(new MemoryMessageDTO(role, message));

		if (list.size() > maxHistorySize) {
			list.subList(0, list.size() - maxHistorySize).clear();
		}
	}

	@Override
	public List<MemoryMessageDTO> getHistory(String conversationId) {

		if (conversationId == null) {
			return Collections.emptyList();
		}
		return memory.getOrDefault(conversationId, Collections.emptyList());
	}

	@Override
	public void clear(String conversationId) {
		memory.remove(conversationId);
	}

	@Override
	public boolean exists(String conversationId) {
	    return conversationId != null && memory.containsKey(conversationId);
	}


}
