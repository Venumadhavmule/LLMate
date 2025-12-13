package com.venu.llm.circuit.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

@Data
@AllArgsConstructor
public class MemoryMessageDTO {

	private String role;  //"user" or "assistant"
	private String content;
}
