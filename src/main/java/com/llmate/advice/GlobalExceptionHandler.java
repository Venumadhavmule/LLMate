package com.llmate.advice;

import com.llmate.dto.ErrorDto;
import com.llmate.exception.LlmErrorCode;
import com.llmate.exception.LlmException;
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
    return buildResponse(LlmErrorCode.LLM_BAD_REQUEST, ex.getMessage(), null);
  }

  @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
  public ResponseEntity<ErrorDto> handleTooLarge(org.springframework.web.multipart.MaxUploadSizeExceededException ex) {
    log.warn("Upload too large: {}", ex.getMessage());
    return ResponseEntity.status(413).body(ErrorDto.of("PayloadTooLarge",
        "uploaded file is too large (spring.servlet.multipart.max-file-size, default 25MB)"));
  }

  @ExceptionHandler(UnsupportedOperationException.class)
  public ResponseEntity<ErrorDto> handleUnsupported(UnsupportedOperationException ex) {
    log.warn("Unsupported capability: {}", ex.getMessage());
    return ResponseEntity.badRequest().body(ErrorDto.of("UnsupportedCapability", ex.getMessage()));
  }

  @ExceptionHandler(LlmException.class)
  public ResponseEntity<ErrorDto> handleLlmException(LlmException ex) {
    LlmErrorCode code = ex.getErrorCode();
    if (code == null) {
      code = LlmErrorCode.LLM_PROVIDER_ERROR;
    }

    if (code.getStatus() >= 500) {
      log.error("LLM error [{}]: {}", code.getCode(), ex.getMessage(), ex);
    } else {
      log.warn("LLM routing/auth error [{}]: {}", code.getCode(), ex.getMessage());
    }

    String hint = switch (code) {
      case LLM_PROVIDER_NOT_FOUND -> "Check available providers at GET /api/v1/providers";
      case LLM_AUTH_FAILED -> "The API key configured for this provider is invalid or missing.";
      case LLM_RATE_LIMIT -> "The provider returned HTTP 429. Retry after a short delay.";
      case LLM_BUDGET_EXCEEDED -> "The spend budget of every candidate deployment or provider is used up for its current window.";
      case LLM_PROVIDER_ERROR -> "The upstream LLM provider returned an error. Check provider status and model name.";
      default -> null;
    };

    ResponseEntity<ErrorDto> res = buildResponse(code, ex.getMessage(), hint);
    if (ex.retryAfter() != null) {
      // seconds until the window resets (or the provider's Retry-After), at least one
      long secs = Math.max(1, (ex.retryAfter().toMillis() + 999) / 1000);
      return ResponseEntity.status(res.getStatusCode()).header("Retry-After", String.valueOf(secs)).body(res.getBody());
    }
    return res;
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<ErrorDto> handleGeneric(Exception ex) {
    log.error("Unexpected error: {}", ex.getMessage(), ex);
    return buildResponse(LlmErrorCode.LLM_INTERNAL_ERROR,
        ex.getMessage() != null ? ex.getMessage() : "An unexpected error occurred", null);
  }

  private ResponseEntity<ErrorDto> buildResponse(LlmErrorCode errorCode, String message, String hint) {
    ErrorDto dto = ErrorDto.of(errorCode.getCode(), message, hint);
    return ResponseEntity.status(errorCode.getStatus()).body(dto);
  }
}
