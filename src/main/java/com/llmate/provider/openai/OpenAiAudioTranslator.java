package com.llmate.provider.openai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmate.exception.LlmAuthException;
import com.llmate.exception.LlmException;
import com.llmate.exception.LlmFailureKind;
import com.llmate.exception.LlmProviderException;
import com.llmate.exception.LlmRateLimitException;
import com.llmate.model.LlmTranscriptionRequest;
import com.llmate.model.LlmTranscriptionResponse;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Audio translation ({@code POST /audio/translations}, LiteLLM {@code audio_translation}) for the {@code openai}
 * provider, and transcription ({@code POST /audio/transcriptions}) for its model-list deployments. Spring AI 2.x has no
 * translation call and its transcription model is global only, so this sends the OpenAI multipart request itself (JDK
 * {@link HttpClient}, no retries: the router owns them). Translation output is always English text.
 */
final class OpenAiAudioTranslator {

    static final String PROVIDER = "openai";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpClient http;
    private final String baseUrl;
    private final String apiKey;
    private final Duration timeout;
    private final String provider;

    OpenAiAudioTranslator(String baseUrl, String apiKey, Duration timeout) {
        this(baseUrl, apiKey, timeout, PROVIDER);
    }

    /** {@code provider}: id reported in responses and errors (the deployment id on model-list deployments). */
    OpenAiAudioTranslator(String baseUrl, String apiKey, Duration timeout, String provider) {
        this.provider = provider;
        // spring.ai.openai.base-url is the bare host (Spring AI adds /v1); LLMate's own base URLs include it
        String base = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.baseUrl = base.endsWith("/v1") ? base : base + "/v1";
        this.apiKey = apiKey;
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    /** Sends the request; {@code language} is not an OpenAI field of translations and is ignored. */
    LlmTranscriptionResponse translate(LlmTranscriptionRequest request) {
        String fmt = request.getResponseFormat() != null ? request.getResponseFormat() : "json";
        return send("/audio/translations", request, fmt, false);
    }

    /**
     * Transcription; whisper models are asked for {@code verbose_json} (duration and segments: per-second price,
     * {@code srt} / {@code vtt} rendering), other models ({@code gpt-4o-transcribe}) for {@code json} with token usage.
     */
    LlmTranscriptionResponse transcribe(LlmTranscriptionRequest request) {
        String model = request.getModel() != null ? request.getModel() : "whisper-1";
        boolean whisper = model.toLowerCase(java.util.Locale.ROOT).startsWith("whisper");
        return send("/audio/transcriptions", request, whisper ? "verbose_json" : "json", true);
    }

    private LlmTranscriptionResponse send(String path, LlmTranscriptionRequest request, String fmt, boolean transcribe) {
        String model = request.getModel() != null ? request.getModel() : "whisper-1";
        String boundary = "----llmate" + System.nanoTime();
        byte[] body;
        try {
            body = multipart(boundary, request, model, fmt, transcribe);
        } catch (IOException e) {
            throw new LlmProviderException(provider, "cannot read the audio: " + e.getMessage(), e);
        }
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (apiKey != null && !apiKey.isBlank()) {
            b.header("Authorization", "Bearer " + apiKey);
        }
        if (timeout != null) {
            b.timeout(timeout);
        }
        HttpResponse<String> res;
        try {
            res = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new LlmProviderException(provider, "audio request failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmProviderException(provider, "audio request interrupted", e);
        }
        if (res.statusCode() / 100 != 2) {
            throw httpError(res.statusCode(), res.headers().allValues("retry-after"), res.body());
        }
        return parse(provider, model, fmt, res.body(), transcribe ? null : "english");
    }

    private static byte[] multipart(String boundary, LlmTranscriptionRequest r, String model, String fmt,
            boolean transcribe) throws IOException {
        var out = new java.io.ByteArrayOutputStream();
        String crlf = "\r\n";
        field(out, boundary, "model", model);
        field(out, boundary, "response_format", fmt);
        if (transcribe && r.getLanguage() != null && !r.getLanguage().isBlank()) {
            field(out, boundary, "language", r.getLanguage());
        }
        if (r.getPrompt() != null) {
            field(out, boundary, "prompt", r.getPrompt());
        }
        if (r.getTemperature() != null) {
            field(out, boundary, "temperature", String.valueOf(r.getTemperature()));
        }
        String name = r.getAudioResource().getFilename() != null ? r.getAudioResource().getFilename() : "audio";
        out.write(("--" + boundary + crlf + "Content-Disposition: form-data; name=\"file\"; filename=\"" + name + "\""
                + crlf + "Content-Type: application/octet-stream" + crlf + crlf).getBytes(StandardCharsets.UTF_8));
        out.write(r.getAudioResource().getContentAsByteArray());
        out.write((crlf + "--" + boundary + "--" + crlf).getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    private static void field(java.io.ByteArrayOutputStream out, String boundary, String name, String value) {
        String part = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n";
        out.writeBytes(part.getBytes(StandardCharsets.UTF_8));
    }

    /** {@code json} and {@code verbose_json} answer an object; {@code text}, {@code srt} and {@code vtt} a plain body. */
    static LlmTranscriptionResponse parse(String model, String fmt, String body) {
        return parse(PROVIDER, model, fmt, body, "english");
    }

    /** {@code language}: the fixed output language (translations), or null to read it from the answer. */
    static LlmTranscriptionResponse parse(String provider, String model, String fmt, String body, String language) {
        if (!fmt.equals("json") && !fmt.equals("verbose_json")) {
            return new LlmTranscriptionResponse(provider, model, body, language, null, null);
        }
        try {
            Map<?, ?> m = JSON.readValue(body, Map.class);
            Object text = m.get("text");
            Object duration = m.get("duration");
            List<LlmTranscriptionResponse.Segment> segments = new ArrayList<>();
            if (m.get("segments") instanceof List<?> ss) {
                for (Object o : ss) {
                    if (o instanceof Map<?, ?> s) {
                        segments.add(LlmTranscriptionResponse.Segment.builder()
                                .id(intOf(s.get("id")))
                                .start(doubleOf(s.get("start")))
                                .end(doubleOf(s.get("end")))
                                .text(s.get("text") == null ? "" : s.get("text").toString())
                                .build());
                    }
                }
            }
            String lang = language != null ? language : m.get("language") instanceof String l ? l : null;
            return new LlmTranscriptionResponse(provider, model, text == null ? "" : text.toString(), lang,
                    duration instanceof Number n ? n.doubleValue() : null, segments.isEmpty() ? null : segments,
                    tokenUsage(m.get("usage")));
        } catch (IOException e) {
            throw new LlmProviderException(provider, "audio answer is not JSON", e);
        }
    }

    /** {@code usage} of type {@code tokens} (gpt-4o-transcribe), as {@link TranscriptionUsage} reads the SDK object. */
    private static LlmTranscriptionResponse.TokenUsage tokenUsage(Object u) {
        if (!(u instanceof Map<?, ?> m) || !"tokens".equals(m.get("type"))) {
            return null;
        }
        long audio = 0;
        long text = 0;
        if (m.get("input_token_details") instanceof Map<?, ?> d) {
            audio = d.get("audio_tokens") instanceof Number n ? n.longValue() : 0;
            text = d.get("text_tokens") instanceof Number n ? n.longValue() : 0;
        }
        if (audio == 0 && text == 0 && m.get("input_tokens") instanceof Number n) {
            text = n.longValue();
        }
        return new LlmTranscriptionResponse.TokenUsage(audio, text,
                m.get("output_tokens") instanceof Number n ? n.longValue() : 0);
    }

    private static int intOf(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }

    private static double doubleOf(Object o) {
        return o instanceof Number n ? n.doubleValue() : 0.0;
    }

    /** Same classification as the wire client: 429 rate limit (with Retry-After), 401/403 auth, others by status. */
    static LlmException httpError(int status, List<String> retryAfter, String body) {
        String msg = body == null || body.isBlank() ? "empty body" : body;
        try {
            Object err = JSON.readValue(msg, Map.class).get("error");
            if (err instanceof Map<?, ?> em && em.get("message") instanceof String s) {
                msg = s;
            }
        } catch (IOException ignored) {
            // not JSON: keep the raw body
        }
        String full = "[" + PROVIDER + "] HTTP " + status + ": " + msg;
        Duration wait = retryAfter == null || retryAfter.isEmpty() ? null : seconds(retryAfter.get(0));
        if (status == 429) {
            return new LlmRateLimitException(full, wait, null);
        }
        if (status == 401 || status == 403) {
            return new LlmAuthException(full);
        }
        return new LlmProviderException(PROVIDER, "HTTP " + status + ": " + msg, status,
                LlmFailureKind.fromStatus(status), wait, null);
    }

    private static Duration seconds(String v) {
        try {
            return Duration.ofSeconds(Long.parseLong(v.trim()));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
