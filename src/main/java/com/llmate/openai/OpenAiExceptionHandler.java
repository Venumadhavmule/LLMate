package com.llmate.openai;

import com.llmate.exception.LlmErrorCode;
import com.llmate.exception.LlmException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

/** OpenAI-shaped errors, scoped to {@link OpenAiController} (the native API keeps {@code ErrorDto}). */
@RestControllerAdvice(assignableTypes = {OpenAiController.class, OpenAiResponsesController.class, OpenAiConversationsController.class, OpenAiCompletionsController.class})
public class OpenAiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(OpenAiExceptionHandler.class);

    @ExceptionHandler(OpenAiController.OpenAiBadRequest.class)
    public ResponseEntity<Map<String, Object>> badRequest(OpenAiController.OpenAiBadRequest ex) {
        return json(400, OpenAiErrors.body(ex.getMessage(), "invalid_request_error", ex.param(), ex.code()), null);
    }

    @ExceptionHandler(OpenAiController.OpenAiNotFound.class)
    public ResponseEntity<Map<String, Object>> notFound(OpenAiController.OpenAiNotFound ex) {
        return json(404, OpenAiErrors.body(ex.getMessage(), "invalid_request_error", ex.param(), "not_found"), null);
    }

    @ExceptionHandler({IllegalArgumentException.class, UnsupportedOperationException.class,
            org.springframework.http.converter.HttpMessageNotReadableException.class})
    public ResponseEntity<Map<String, Object>> illegal(Exception ex) {
        return json(400, OpenAiErrors.body(ex.getMessage(), "invalid_request_error", null, null), null);
    }

    @ExceptionHandler(LlmException.class)
    public ResponseEntity<Map<String, Object>> llm(LlmException ex) {
        LlmErrorCode c = ex.getErrorCode();
        if (c.getStatus() >= 500) {
            log.error("LLM error [{}]: {}", c.getCode(), ex.getMessage(), ex);
        }
        String retry = null;
        if (ex.retryAfter() != null) {
            retry = String.valueOf(Math.max(1, (ex.retryAfter().toMillis() + 999) / 1000));
        }
        return json(c.getStatus(), OpenAiErrors.body(ex.getMessage(), OpenAiErrors.typeOf(c), null, OpenAiErrors.codeOf(c)), retry);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> generic(Exception ex) {
        log.error("Unexpected error: {}", ex.getMessage(), ex);
        return json(500, OpenAiErrors.body(ex.getMessage() != null ? ex.getMessage() : "internal error", "server_error", null, null), null);
    }

    private static ResponseEntity<Map<String, Object>> json(int status, Map<String, Object> body, String retryAfter) {
        var b = ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON);
        if (retryAfter != null) {
            b.header("Retry-After", retryAfter);
        }
        return b.body(body);
    }
}
