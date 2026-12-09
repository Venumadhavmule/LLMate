package com.llmate.provider;

import com.llmate.exception.LlmAuthException;
import com.llmate.exception.LlmException;
import com.llmate.exception.LlmFailureKind;
import com.llmate.exception.LlmProviderException;
import com.llmate.exception.LlmRateLimitException;
import com.anthropic.errors.AnthropicServiceException;
import com.openai.core.http.Headers;
import com.openai.errors.OpenAIServiceException;
import org.springframework.http.HttpHeaders;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Single place that turns any throwable raised by a provider client into a typed
 * {@link LlmException} carrying an {@link LlmFailureKind}, the upstream HTTP status and the
 * provider's {@code Retry-After}.
 *
 * <p>All adapters delegate here, so retry / fallback logic never has to look at messages.
 */
public final class ProviderErrorClassifier {

    private static final Pattern STATUS_IN_MESSAGE = Pattern.compile(
            "(?:HTTP|status|Status|code)[\\s:=-]*(\\d{3})\\b|^\\s*(\\d{3})\\s*[:\\-]"
                    + "|\\b(400|401|403|404|408|413|422|429|500|502|503|504|529)\\b");

    private ProviderErrorClassifier() {
    }

    public static LlmException classify(String provider, Throwable ex) {
        if (ex instanceof LlmException already) {
            return already;
        }

        int status = -1;
        String body = null;
        Duration retryAfter = null;
        Boolean hint = null;
        String extra = "";

        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof OpenAIServiceException sdk) {
                // OpenAI Java SDK (used by the OpenAI-compatible adapters): the message keeps only the
                // provider's "message" field, so the error code and the headers are read from the exception.
                status = sdk.statusCode();
                HttpHeaders headers = toSpring(sdk.headers());
                retryAfter = parseRetryAfter(headers);
                hint = parseShouldRetry(headers);
                extra = sdk.code().orElse("") + " " + sdk.type().orElse("");
                break;
            }
            if (t instanceof AnthropicServiceException sdk) {
                // Anthropic Java SDK (the Anthropic adapter): the same header and status shape as the OpenAI SDK.
                status = sdk.statusCode();
                HttpHeaders headers = toSpring(sdk.headers());
                retryAfter = parseRetryAfter(headers);
                hint = parseShouldRetry(headers);
                break;
            }
            if (t instanceof HttpStatusCodeException http) {
                status = http.getStatusCode().value();
                body = http.getResponseBodyAsString();
                retryAfter = parseRetryAfter(http.getResponseHeaders());
                hint = parseShouldRetry(http.getResponseHeaders());
                break;
            }
            if (t instanceof WebClientResponseException web) {
                status = web.getStatusCode().value();
                body = web.getResponseBodyAsString();
                retryAfter = parseRetryAfter(web.getHeaders());
                hint = parseShouldRetry(web.getHeaders());
                break;
            }
            if (t == t.getCause()) {
                break;
            }
        }

        String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        String text = (body != null && !body.isBlank() ? body : msg);
        String haystack = (msg + " " + (body != null ? body : "") + " " + extra).toLowerCase(Locale.ROOT);

        if (status < 0) {
            status = statusFromMessage(msg);
        }

        LlmFailureKind kind = refine(status, haystack);
        if (kind == LlmFailureKind.UNKNOWN && status < 0) {
            kind = connectionKind(ex);
        }

        String shown = status > 0 ? "HTTP " + status + ": " + text : text;
        LlmException typed = switch (kind) {
            case AUTHENTICATION -> new LlmAuthException("[" + provider + "] Authentication failed (" + shown + ")", ex);
            case RATE_LIMIT -> new LlmRateLimitException("[" + provider + "] Rate limit exceeded (" + shown + ")",
                    retryAfter, ex);
            default -> new LlmProviderException(provider, shown, status, kind, retryAfter, ex);
        };
        return typed.withShouldRetryHint(hint);
    }

    /** Copies the headers of the OpenAI SDK into Spring's case-insensitive map. */
    static HttpHeaders toSpring(Headers headers) {
        HttpHeaders out = new HttpHeaders();
        if (headers != null) {
            for (String name : headers.names()) {
                out.addAll(name, headers.values(name));
            }
        }
        return out;
    }

    /** Same copy for the Anthropic SDK's header type. */
    static HttpHeaders toSpring(com.anthropic.core.http.Headers headers) {
        HttpHeaders out = new HttpHeaders();
        if (headers != null) {
            for (String name : headers.names()) {
                out.addAll(name, headers.values(name));
            }
        }
        return out;
    }

    /** {@code x-should-retry: true|false} sent by Anthropic / OpenAI. */
    static Boolean parseShouldRetry(HttpHeaders headers) {
        String v = headers != null ? headers.getFirst("x-should-retry") : null;
        if (v == null) {
            return null;
        }
        return "true".equalsIgnoreCase(v.trim()) ? Boolean.TRUE
                : "false".equalsIgnoreCase(v.trim()) ? Boolean.FALSE : null;
    }

    /** Refines the status-derived kind with markers found in the provider's message / body. */
    static LlmFailureKind refine(int status, String lower) {
        if (lower.contains("context_length_exceeded") || lower.contains("maximum context length")
                || lower.contains("context window") || lower.contains("prompt is too long")
                || lower.contains("too many tokens") && status == 400) {
            return LlmFailureKind.CONTEXT_WINDOW_EXCEEDED;
        }
        if (lower.contains("content_policy_violation") || lower.contains("content_filter")
                || lower.contains("content management policy") || lower.contains("responsibleaipolicyviolation")) {
            return LlmFailureKind.CONTENT_POLICY;
        }
        if (status > 0) {
            return LlmFailureKind.fromStatus(status);
        }
        if (lower.contains("invalid_api_key") || lower.contains("authentication_error")
                || lower.contains("unauthorized")) {
            return LlmFailureKind.AUTHENTICATION;
        }
        if (lower.contains("rate_limit") || lower.contains("too many requests") || lower.contains("quota")) {
            return LlmFailureKind.RATE_LIMIT;
        }
        if (lower.contains("overloaded")) {
            return LlmFailureKind.SERVICE_UNAVAILABLE;
        }
        return LlmFailureKind.UNKNOWN;
    }

    static int statusFromMessage(String msg) {
        Matcher m = STATUS_IN_MESSAGE.matcher(msg);
        if (m.find()) {
            String g = m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
            int s = Integer.parseInt(g);
            if (s >= 400 && s < 600) {
                return s;
            }
        }
        return -1;
    }

    static LlmFailureKind connectionKind(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof SocketTimeoutException || t instanceof TimeoutException
                    || t instanceof java.net.http.HttpTimeoutException) {
                return LlmFailureKind.TIMEOUT;
            }
            if (t instanceof ConnectException || t instanceof UnknownHostException
                    || t instanceof java.net.http.HttpConnectTimeoutException
                    || t instanceof org.springframework.web.client.ResourceAccessException
                    || t instanceof IOException) {
                return LlmFailureKind.CONNECTION;
            }
            if (t == t.getCause()) {
                break;
            }
        }
        return LlmFailureKind.UNKNOWN;
    }

    static Duration parseRetryAfter(HttpHeaders headers) {
        if (headers == null) {
            return null;
        }
        String v = headers.getFirst("retry-after");
        if (v == null) {
            return null;
        }
        try {
            double seconds = Double.parseDouble(v.trim());
            return seconds >= 0 ? Duration.ofMillis((long) (seconds * 1000)) : null;
        } catch (NumberFormatException e) {
            try { // HTTP-date form, e.g. "Wed, 21 Oct 2026 07:28:00 GMT"
                java.time.Duration d = java.time.Duration.between(java.time.Instant.now(),
                        java.time.ZonedDateTime.parse(v.trim(),
                                java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
                return d.isNegative() ? Duration.ZERO : d;
            } catch (java.time.format.DateTimeParseException ex) {
                return null;
            }
        }
    }
}
