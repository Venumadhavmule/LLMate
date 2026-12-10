package com.llmate.openai;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class OpenAiHeadersFilterTest {

    private MockHttpServletResponse run(String uri, String reqId) throws Exception {
        var req = new MockHttpServletRequest("POST", uri);
        if (reqId != null) req.addHeader("X-Request-Id", reqId);
        var res = new MockHttpServletResponse();
        new OpenAiHeadersFilter().doFilter(req, res, new MockFilterChain(new jakarta.servlet.http.HttpServlet() {
            @Override
            protected void service(jakarta.servlet.http.HttpServletRequest q, jakarta.servlet.http.HttpServletResponse r)
                    throws java.io.IOException {
                r.getWriter().write("{}");
            }
        }));
        return res;
    }

    @Test
    void generatesIdAndProcessingTime() throws Exception {
        var res = run("/v1/chat/completions", null);
        assertThat(res.getHeader("x-request-id")).startsWith("req_");
        assertThat(res.getHeader("openai-processing-ms")).matches("\\d+");
    }

    @Test
    void echoesCallerIdAndSkipsNativeApi() throws Exception {
        assertThat(run("/v1/embeddings", "abc").getHeader("x-request-id")).isEqualTo("abc");
        assertThat(run("/api/v1/chat", null).getHeader("x-request-id")).isNull();
    }
}
