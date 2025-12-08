package com.venu.llm.circuit.exception;

import java.time.OffsetDateTime;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.venu.llm.circuit.dto.ErrorResponseDto;
import com.venu.llm.circuit.enums.ErrorCodeEnum;

import jakarta.servlet.http.HttpServletRequest;

@RestControllerAdvice
public class GlobalExceptionHandler {

	@ExceptionHandler(AppException.class)
	public ResponseEntity<ErrorResponseDto> handleAppException(
			AppException ex, HttpServletRequest request) {

		HttpStatus status = switch (ex.getErrorCode()) {
		case BAD_REQUEST, INVALID_MODEL, INVALID_PROVIDER -> HttpStatus.BAD_REQUEST;
		case DOWNSTREAM_ERROR, TIMEOUT -> HttpStatus.BAD_GATEWAY;
		default -> HttpStatus.INTERNAL_SERVER_ERROR;
		};

		ErrorResponseDto response = ErrorResponseDto.builder()
				.errorCode(ex.getErrorCode())
				.message(ex.getMessage())
				.timestamp(OffsetDateTime.now())
				.path(request.getRequestURI())
				.details(null)
				.build();

		return ResponseEntity.status(status).body(response);

	}
	
	@ExceptionHandler(MethodArgumentNotValidException.class)
	public ResponseEntity<ErrorResponseDto> handleValidationException(
			MethodArgumentNotValidException ex, HttpServletRequest request){
		
		List<String> details = ex.getBindingResult().getFieldErrors().stream()
				.map(f -> f.getField() +": "+f.getDefaultMessage())
				.toList();
		
		ErrorResponseDto response = ErrorResponseDto.builder()
				.errorCode(ErrorCodeEnum.BAD_REQUEST)
				.message("Validation failed")
				.timestamp(OffsetDateTime.now())
				.path(request.getRequestURI())
				.details(details)
				.build();		
				
		return ResponseEntity.badRequest().body(response);
	}	
	
	@ExceptionHandler(Exception.class)
	public ResponseEntity<ErrorResponseDto> handleUnexpected(Exception ex, HttpServletRequest request){
	
	ErrorResponseDto body = ErrorResponseDto.builder()
				.errorCode(ErrorCodeEnum.INTERNAL_ERROR)
				.message("Unexpected error occured")
				.timestamp(OffsetDateTime.now())
				.path(request.getRequestURI()).details(List.of(ex.getMessage()))
				.build();
			
		return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(body);
    }
	
	@ExceptionHandler(RateLimitExceededException.class)
	public ResponseEntity<ErrorResponseDto> handleRateLimitException(RateLimitExceededException ex, HttpServletRequest request){
		ErrorResponseDto body = ErrorResponseDto.builder()
				// You might want to add a RATE_LIMIT_EXCEEDED to your ErrorCodeEnum
				.errorCode(ErrorCodeEnum.INTERNAL_ERROR) 
				.message("Rate Limit Exceeded: " + ex.getMessage())
				.timestamp(OffsetDateTime.now())
				.path(request.getRequestURI())
				.details(List.of("Upstream provider rejected the request due to traffic volume"))
				.build();
		
		// Fix: Return 429 TOO_MANY_REQUESTS, not 500
		return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(body);
	}
}