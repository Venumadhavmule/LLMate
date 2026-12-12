package com.llmate.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Minimal MCP client over the streamable HTTP transport (JSON-RPC 2.0 by POST; the answer is JSON or one SSE event).
 * Only what the gateway needs: {@code initialize}, {@code tools/list}, {@code tools/call}.
 */
public class McpClient {

    /** A tool advertised by a server. */
    public record Tool(String name, String description, Map<String, Object> inputSchema) {
    }

    /** Result of {@code tools/call}: the text content and the {@code isError} flag. */
    public record CallResult(String text, boolean error) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    private final String name;
    private final String url;
    private final Map<String, String> headers;
    private final Duration timeout;
    private final AtomicInteger ids = new AtomicInteger();
    private String sessionId;
    private boolean initialized;

    public McpClient(String name, String url, Map<String, String> headers, Duration timeout) {
        this.name = name;
        this.url = url;
        this.headers = headers == null ? Map.of() : headers;
        this.timeout = timeout;
    }

    public String name() {
        return name;
    }

    @SuppressWarnings("unchecked")
    public synchronized List<Tool> listTools() {
        init();
        List<Tool> out = new ArrayList<>();
        String cursor = null;
        do {
            Map<String, Object> params = new LinkedHashMap<>();
            if (cursor != null) {
                params.put("cursor", cursor);
            }
            Map<String, Object> r = rpc("tools/list", params);
            if (r.get("tools") instanceof List<?> l) {
                for (Object o : l) {
                    Map<String, Object> t = (Map<String, Object>) o;
                    out.add(new Tool(String.valueOf(t.get("name")), t.get("description") == null ? null : t.get("description").toString(),
                            t.get("inputSchema") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of("type", "object")));
                }
            }
            cursor = r.get("nextCursor") instanceof String s && !s.isEmpty() ? s : null;
        } while (cursor != null);
        return out;
    }

    @SuppressWarnings("unchecked")
    public synchronized CallResult callTool(String tool, Map<String, Object> arguments) {
        init();
        Map<String, Object> r = rpc("tools/call", Map.of("name", tool, "arguments", arguments == null ? Map.of() : arguments));
        StringBuilder sb = new StringBuilder();
        if (r.get("content") instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof Map<?, ?> m && m.get("text") != null) {
                    if (sb.length() > 0) {
                        sb.append('\n');
                    }
                    sb.append(m.get("text"));
                }
            }
        }
        return new CallResult(sb.toString(), Boolean.TRUE.equals(r.get("isError")));
    }

    private void init() {
        if (initialized) {
            return;
        }
        rpc("initialize", Map.of("protocolVersion", "2025-03-26", "capabilities", Map.of(),
                "clientInfo", Map.of("name", "llmate", "version", "1")));
        send(Map.of("jsonrpc", "2.0", "method", "notifications/initialized"), false);
        initialized = true;
    }

    private Map<String, Object> rpc(String method, Map<String, Object> params) {
        int id = ids.incrementAndGet();
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("jsonrpc", "2.0");
        req.put("id", id);
        req.put("method", method);
        req.put("params", params);
        Map<String, Object> reply = send(req, true);
        if (reply.get("error") instanceof Map<?, ?> e) {
            throw new McpException("MCP server '" + name + "' " + method + ": " + e.get("message"));
        }
        Object result = reply.get("result");
        @SuppressWarnings("unchecked")
        Map<String, Object> m = result instanceof Map<?, ?> r ? (Map<String, Object>) r : Map.of();
        return m;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> send(Map<String, Object> body, boolean expectReply) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(timeout)
                    .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream");
            headers.forEach(b::header);
            if (sessionId != null) {
                b.header("Mcp-Session-Id", sessionId);
            }
            HttpResponse<String> r = HTTP.send(b.POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body))).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() >= 400) {
                throw new McpException("MCP server '" + name + "' answered HTTP " + r.statusCode());
            }
            r.headers().firstValue("Mcp-Session-Id").ifPresent(s -> sessionId = s);
            if (!expectReply) {
                return Map.of();
            }
            String text = r.body();
            if (r.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream")) {
                String found = null;
                for (String line : text.split("\\R")) {
                    if (line.startsWith("data:")) {
                        String d = line.substring(5).trim();
                        if (d.contains("\"result\"") || d.contains("\"error\"")) {
                            found = d;
                        }
                    }
                }
                if (found == null) {
                    throw new McpException("MCP server '" + name + "' sent no result");
                }
                text = found;
            }
            return MAPPER.readValue(text, Map.class);
        } catch (IOException e) {
            throw new McpException("MCP server '" + name + "' unreachable: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new McpException("MCP call interrupted");
        }
    }

    /** Transport or protocol failure of an MCP server. */
    public static class McpException extends com.llmate.exception.LlmException {
        public McpException(String m) {
            super(com.llmate.exception.LlmErrorCode.LLM_PROVIDER_ERROR, m);
        }
    }
}
