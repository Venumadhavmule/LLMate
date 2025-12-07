package com.venu.llm.circuit.mapper;

import org.modelmapper.ModelMapper;
import org.springframework.stereotype.Component;

import com.venu.llm.circuit.dto.ChatRequestDto;
import com.venu.llm.circuit.model.LlmPromptRequest;

@Component
public class ChatMapper {

	private final ModelMapper mapper;

	public ChatMapper(ModelMapper mapper) {
		this.mapper = mapper;
	}

	public LlmPromptRequest toLlmPromptRequest(ChatRequestDto dto) {
		
		// Using ModelMapper to map shared fields;
		// we manually set provider/model since they are important.
		
		LlmPromptRequest request = mapper.map(dto, LlmPromptRequest.class);
		request.setModel(dto.getModel());
		request.setProvider(dto.getProvider());
		return request;
	}
}
