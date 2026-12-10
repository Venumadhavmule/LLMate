package com.llmate.openai;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.UUID;

/**
 * OpenAI response headers on {@code /v1/*}: {@code x-request-id} (the caller's own id when it sends one, else
 * {@code req_<hex>}) and {@code openai-processing-ms} (set just before the body is written; not available on
 * asynchronous responses such as streams, whose headers are committed by the container).
 */
@Component
public class OpenAiHeadersFilter extends OncePerRequestFilter {

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/v1/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String id = req.getHeader("X-Request-Id");
        if (id == null || id.isBlank() || id.length() > 200) {
            id = "req_" + UUID.randomUUID().toString().replace("-", "");
        }
        res.setHeader("x-request-id", id);
        chain.doFilter(req, new Timed(res, System.nanoTime()));
    }

    private static final class Timed extends HttpServletResponseWrapper {
        private final long start;
        private boolean stamped;

        Timed(HttpServletResponse r, long start) {
            super(r);
            this.start = start;
        }

        private void stamp() {
            if (!stamped && !isCommitted()) {
                stamped = true;
                setHeader("openai-processing-ms", String.valueOf((System.nanoTime() - start) / 1_000_000));
            }
        }

        @Override public ServletOutputStream getOutputStream() throws IOException { stamp(); return super.getOutputStream(); }
        @Override public PrintWriter getWriter() throws IOException { stamp(); return super.getWriter(); }
        @Override public void flushBuffer() throws IOException { stamp(); super.flushBuffer(); }
        @Override public void sendError(int sc) throws IOException { stamp(); super.sendError(sc); }
        @Override public void sendError(int sc, String msg) throws IOException { stamp(); super.sendError(sc, msg); }
    }
}
