package com.llmate.openai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmate.config.LlmateProperties;
import com.llmate.gateway.LlmGateway;
import com.llmate.model.LlmPassthroughRequest;
import com.llmate.model.LlmPassthroughResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.Part;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Catch-all for the OpenAI endpoints LLMate does not implement itself (files, batches, images/edits, vector stores...):
 * forwards method, path, query and body unchanged to an {@code openai-passthrough} deployment. Spring picks the most
 * specific mapping, so every endpoint with its own handler keeps it; only unmapped paths arrive here.
 *
 * <p>Target: header {@code x-llmate-model}, else the JSON {@code model} field or the multipart {@code model} part, else
 * {@code llmate.openai-passthrough.default-model}, else 400.
 */
@RestController
@RequestMapping("/v1")
public class OpenAiPassthroughController {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final LlmGateway gateway;
    private final LlmateProperties props;

    private final WireIdAffinity affinity;

    public OpenAiPassthroughController(LlmGateway gateway, LlmateProperties props, WireIdAffinity affinity) {
        this.gateway = gateway;
        this.props = props;
        this.affinity = affinity;
    }

    @RequestMapping("/**")
    public ResponseEntity<byte[]> forward(HttpServletRequest req, jakarta.servlet.http.HttpServletResponse http) throws IOException {
        boolean wantStream = false;
        String path = req.getRequestURI().substring(req.getRequestURI().indexOf("/v1/") + 3);
        String contentType = req.getContentType();
        boolean multipart = contentType != null && contentType.toLowerCase().startsWith("multipart/");
        byte[] body;
        String modelFromBody = null;
        java.util.function.Function<String, byte[]> bodyForModel = null;
        if (multipart) {
            String boundary = "llmate" + UUID.randomUUID().toString().replace("-", "");
            java.util.List<Object[]> parts = new java.util.ArrayList<>();
            try {
                for (Part part : req.getParts()) {
                    byte[] bytes;
                    try (var in = part.getInputStream()) {
                        bytes = in.readAllBytes();
                    }
                    if ("stream".equals(part.getName()) && part.getSubmittedFileName() == null) {
                        wantStream = "true".equalsIgnoreCase(new String(bytes, StandardCharsets.UTF_8).trim());
                    }
                    boolean isModel = "model".equals(part.getName()) && part.getSubmittedFileName() == null;
                    if (isModel) {
                        modelFromBody = new String(bytes, StandardCharsets.UTF_8).trim();
                    }
                    parts.add(new Object[] {part.getHeader("Content-Disposition"), part.getContentType(), bytes, isModel});
                }
            } catch (jakarta.servlet.ServletException e) {
                throw new OpenAiController.OpenAiBadRequest("invalid multipart body: " + e.getMessage(), null, "invalid_request");
            }
            java.util.function.Function<String, byte[]> build = m -> {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                for (Object[] p : parts) {
                    out.writeBytes(("--" + boundary + "\r\nContent-Disposition: " + p[0] + "\r\n").getBytes(StandardCharsets.UTF_8));
                    if (p[1] != null) {
                        out.writeBytes(("Content-Type: " + p[1] + "\r\n").getBytes(StandardCharsets.UTF_8));
                    }
                    out.writeBytes("\r\n".getBytes(StandardCharsets.UTF_8));
                    out.writeBytes(m != null && (boolean) p[3] ? m.getBytes(StandardCharsets.UTF_8) : (byte[]) p[2]);
                    out.writeBytes("\r\n".getBytes(StandardCharsets.UTF_8));
                }
                out.writeBytes(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
                return out.toByteArray();
            };
            body = build.apply(null);
            bodyForModel = modelFromBody == null ? null : build;
            contentType = "multipart/form-data; boundary=" + boundary;
        } else {
            body = req.getInputStream().readAllBytes();
            if (body.length > 0 && contentType != null && contentType.toLowerCase().contains("json")) {
                try {
                    Map<String, Object> json = MAPPER.readValue(body, new com.fasterxml.jackson.core.type.TypeReference<>() {});
                    wantStream = Boolean.TRUE.equals(json.get("stream"));
                    if (json.get("model") instanceof String s) {
                        modelFromBody = s;
                        bodyForModel = m -> {
                            json.put("model", m);
                            try {
                                return MAPPER.writeValueAsBytes(json);
                            } catch (IOException e) {
                                throw new IllegalStateException(e);
                            }
                        };
                    }
                } catch (IOException ignored) {
                    // not an object: the model comes from the header or the default
                }
            }
        }
        // an id created on a deployment is read on it (no fallback)
        String pinned = affinity.lookup(path).orElse(null);
        String model = firstNonBlank(req.getHeader("x-llmate-model"), modelFromBody,
                props.getOpenaiPassthrough().getDefaultModel());
        if (model == null && pinned == null) {
            throw new OpenAiController.OpenAiBadRequest("'model' is required to route " + req.getMethod() + " /v1" + path
                    + " (JSON field, multipart part or x-llmate-model header; or set llmate.openai-passthrough.default-model)",
                    "model", "missing_required_parameter");
        }
        // a streamed edit is relayed as the bytes arrive (as streamed generations are); other streams stay buffered
        boolean relay = wantStream && path.matches("/images/edits/?");
        var meta = gateway.passthroughWithMeta(model,
                new LlmPassthroughRequest(req.getMethod(), path, req.getQueryString(), contentType, body, bodyForModel, relay),
                Set.of(), pinned);
        gateway.router().deployments().deploymentOfServedBy(meta.servedBy())
                .ifPresent(d -> affinity.record(meta.value().body(), d.id()));
        LlmPassthroughResponse r = meta.value();
        if (relay && r.stream() != null) {
            return relayEdit(meta.servedBy(), r, http);
        }
        recordImageSpend(path, meta.servedBy(), r);
        ResponseEntity.BodyBuilder ok = OpenAiController.withRateLimit(ResponseEntity.status(r.status()), gateway, meta.servedBy());
        if (r.contentType() != null) {
            ok.contentType(MediaType.parseMediaType(r.contentType()));
        }
        return ok.body(r.body());
    }

    private ResponseEntity<byte[]> relayEdit(String servedBy, LlmPassthroughResponse r, jakarta.servlet.http.HttpServletResponse http)
            throws IOException {
        OpenAiController.withRateLimit(ResponseEntity.ok(), gateway, servedBy).build().getHeaders()
                .forEach((k, v) -> v.forEach(x -> http.addHeader(k, x)));
        http.setStatus(r.status());
        if (r.contentType() != null) {
            http.setContentType(r.contentType());
        }
        int completed = 0;
        String size = null;
        String quality = null;
        var tail = new StringBuilder();
        try (var in = r.stream(); var os = http.getOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
                os.flush();
                tail.append(new String(buf, 0, n, StandardCharsets.ISO_8859_1));
                int nl;
                while ((nl = tail.indexOf("\n")) >= 0) {
                    String line = tail.substring(0, nl).trim();
                    tail.delete(0, nl + 1);
                    if (line.startsWith("data:") && line.contains(".completed\"")) {
                        try {
                            var ev = MAPPER.readTree(line.substring(5).trim());
                            completed++;
                            size = ev.hasNonNull("size") ? ev.get("size").asText() : size;
                            quality = ev.hasNonNull("quality") ? ev.get("quality").asText() : quality;
                        } catch (IOException ignored) {
                            // relayed all the same
                        }
                    }
                }
            }
        } finally {
            if (completed > 0 && r.status() / 100 == 2) {
                try {
                    gateway.recordSpendOfServed(servedBy, gateway.imageCostOfServed(servedBy, completed, size, quality));
                } catch (RuntimeException ignored) {
                    // unpriced model
                }
            }
        }
        return null;
    }

    /** {@code images/edits} and {@code images/variations} are priced like generations: images returned, size / quality as the answer states them. */
    private void recordImageSpend(String path, String servedBy, LlmPassthroughResponse r) {
        if (r.status() / 100 != 2 || !path.matches("/images/(edits|variations)/?")) {
            return;
        }
        try {
            var json = MAPPER.readTree(r.body());
            int n = json.path("data").size();
            if (n > 0) {
                Double cost = gateway.imageCostOfServed(servedBy, n,
                        json.hasNonNull("size") ? json.get("size").asText() : null,
                        json.hasNonNull("quality") ? json.get("quality").asText() : null);
                gateway.recordSpendOfServed(servedBy, cost);
            }
        } catch (IOException | RuntimeException ignored) {
            // unpriced or not JSON: the answer is forwarded all the same
        }
    }

    private static String firstNonBlank(String... vs) {
        for (String v : vs) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }
}
