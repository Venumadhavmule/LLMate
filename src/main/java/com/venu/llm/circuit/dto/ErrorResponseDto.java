package com.venu.llm.circuit.dto;

import java.time.OffsetDateTime;
import java.util.List;

import com.venu.llm.circuit.enums.ErrorCodeEnum;

import lombok.Builder;
import lombok.Data;


@Data
@Builder
public class ErrorResponseDto {

	private ErrorCodeEnum errorCode;
	
	private String message;
	
	private OffsetDateTime timestamp;
	
	private String path;
	
	private List<String> details;
	
}
