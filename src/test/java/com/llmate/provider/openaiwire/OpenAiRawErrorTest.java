package com.llmate.provider.openaiwire;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.exception.LlmException;
import com.llmate.openai.OpenAiExceptionHandler;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

/** Raw errors (plan slice C): the upstream status and body of a wire deployment reach the client unchanged. */
class OpenAiRawErrorTest {

    private final OpenAiExceptionHandler handler = new OpenAiExceptionHandler();

    @Test
    void upstream400WithParamIsReturnedAsIs() {
        String body = "{\"error\":{\"message\":\"bad temp\",\"type\":\"invalid_request_error\",\"param\":\"temperature\",\"code\":\"invalid_value\"}}";
        LlmException ex = OpenAiWireClient.httpError("w-1", 400, List.of(), body);

        ResponseEntity<?> r = handler.llm(ex);

        assertThat(r.getStatusCode().value()).isEqualTo(400);
        assertThat(r.getBody()).isEqualTo(body);
    }

    @Test
    void upstream429KeepsBodyAndRetryAfter() {
        String body = "{\"error\":{\"message\":\"slow down\",\"type\":\"rate_limit_error\",\"param\":null,\"code\":\"rate_limit_exceeded\"}}";
        LlmException ex = OpenAiWireClient.httpError("w-1", 429, List.of("7"), body);

        ResponseEntity<?> r = handler.llm(ex);

        assertThat(r.getStatusCode().value()).isEqualTo(429);
        assertThat(r.getBody()).isEqualTo(body);
        assertThat(r.getHeaders().getFirst("Retry-After")).isEqualTo("7");
    }

    @Test
    void nonJsonUpstreamBodyFallsBackToTheOpenAiShape() {
        LlmException ex = OpenAiWireClient.httpError("w-1", 502, List.of(), "<html>bad gateway</html>");

        ResponseEntity<?> r = handler.llm(ex);

        assertThat(r.getBody().toString()).contains("error", "bad gateway");
    }
}
