package com.llmate.advice;

import com.llmate.dto.ErrorDto;
import com.llmate.exception.LlmAuthException;
import com.llmate.exception.LlmException;
import com.llmate.exception.LlmNoProviderFoundException;
import com.llmate.exception.LlmRateLimitException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;

/**
 * Global exception handler for all LLM-related operations.
 * Extracts basic error handling out of the controller for a cleaner
 * architecture.
 */
@ControllerAdvice
public class GlobalExceptionHandler {

  private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<ErrorDto> handleBadRequest(IllegalArgumentException ex) {
    log.warn("Bad request: {}", ex.getMessage());
    return ResponseEntity.badRequest().body(ErrorDto.of(
        "BadRequest",
        ex.getMessage()));
  }

  @ExceptionHandler(LlmNoProviderFoundException.class)
  public ResponseEntity<ErrorDto> handleNoProviderFound(LlmNoProviderFoundException ex) {
    log.warn("Routing failed: {}", ex.getMessage());
    return ResponseEntity.status(404).body(ErrorDto.of(
        "ProviderNotFound",
        ex.getMessage(),
        "Check available providers at GET /api/v1/providers"));
  }

  @ExceptionHandler(LlmAuthException.class)
  public ResponseEntity<ErrorDto> handleAuthException(LlmAuthException ex) {
    log.warn("Upstream auth failed: {}", ex.getMessage());
    return ResponseEntity.status(401).body(ErrorDto.of(
        "UpstreamAuthenticationFailed",
        ex.getMessage(),
        "The API key configured for this provider is invalid or missing."));
  }

  @ExceptionHandler(LlmRateLimitException.class)
  public ResponseEntity<ErrorDto> handleRateLimit(LlmRateLimitException ex) {
    log.warn("Rate limited upstream: {}", ex.getMessage());
    return ResponseEntity.status(429).body(ErrorDto.of(
        "RateLimitExceeded",
        ex.getMessage(),
        "The provider returned HTTP 429. Retry after a short delay, or route to a different provider."));
  }

  @ExceptionHandler(LlmException.class)
  public ResponseEntity<ErrorDto> handleLlmException(LlmException ex) {
    log.error("LLM error: {}", ex.getMessage());
    return ResponseEntity.status(502).body(ErrorDto.of(
        ex.getClass().getSimpleName(),
        ex.getMessage(),
        "The upstream LLM provider returned an error. Check provider status and model name."));
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<ErrorDto> handleGeneric(Exception ex) {
    log.error("Unexpected error: {}", ex.getMessage(), ex);
    return ResponseEntity.status(500).body(ErrorDto.of(
        "InternalError",
        ex.getMessage() != null ? ex.getMessage() : "An unexpected error occurred"));
  }
}
