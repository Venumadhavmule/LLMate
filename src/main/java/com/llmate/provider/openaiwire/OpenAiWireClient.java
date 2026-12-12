package com.llmate.provider.openaiwire;

import com.llmate.exception.LlmAuthException;
import com.llmate.exception.LlmException;
import com.llmate.exception.LlmFailureKind;
import com.llmate.exception.LlmProviderException;
import com.llmate.exception.LlmRateLimitException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

/**
 * Plain HTTP client of the {@code openai-passthrough} adapter (JDK {@link HttpClient}, no SDK, no retries: the router
 * owns them). Sends JSON to {@code {base-url}{path}} with {@code Authorization: Bearer} and the optional organization.
 */
final class OpenAiWireClient {

    private final HttpClient http;
    private final String baseUrl;
    private final String apiKey;
    private final String organization;
    private final Duration timeout;

    /** Azure OpenAI mode: deployment name (the model), {@code api-version} and optional Entra bearer; null model = plain OpenAI. */
    private String azureDeployment;
    private String azureApiVersion;
    private java.util.function.Supplier<String> azureBearer;

    /** Switches to the Azure endpoint style: {@code /openai/deployments/{deployment}/...?api-version=}, {@code api-key} or Entra bearer. */
    OpenAiWireClient azure(String deployment, String apiVersion, java.util.function.Supplier<String> bearer) {
        this.azureDeployment = deployment;
        this.azureApiVersion = apiVersion == null || apiVersion.isBlank() ? "2024-10-21" : apiVersion;
        this.azureBearer = bearer;
        return this;
    }

    private static final java.util.regex.Pattern AZURE_DEPLOYMENT_PATH = java.util.regex.Pattern.compile(
            "^/(chat/completions|completions|embeddings|images/(generations|edits)|audio/(speech|transcriptions|translations))(/.*)?$");

    /** The URL of an OpenAI path: as is for OpenAI, the Azure layout with {@code api-version} for Azure. */
    String url(String path, String query) {
        if (azureDeployment == null) {
            return baseUrl + path + (query == null || query.isBlank() ? "" : "?" + query);
        }
        String p = AZURE_DEPLOYMENT_PATH.matcher(path).matches()
                ? "/openai/deployments/" + azureDeployment + path : "/openai" + path;
        String q = query == null || query.isBlank() ? "" : query + "&";
        return baseUrl + p + "?" + q + "api-version=" + azureApiVersion;
    }

    private void auth(HttpRequest.Builder b) {
        if (azureDeployment != null) {
            if (azureBearer != null) {
                b.header("Authorization", "Bearer " + azureBearer.get());
            } else if (apiKey != null && !apiKey.isBlank()) {
                b.header("api-key", apiKey);
            }
            return;
        }
        if (apiKey != null && !apiKey.isBlank()) {
            b.header("Authorization", "Bearer " + apiKey);
        }
    }

    OpenAiWireClient(String baseUrl, String apiKey, String organization, Duration timeout) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
        this.organization = organization;
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    /** Blocking POST; the body is returned as text whatever the status (the caller maps errors). */
    HttpResponse<String> post(String path, String json) throws IOException, InterruptedException {
        return http.send(request(path, json), HttpResponse.BodyHandlers.ofString());
    }

    /** Streaming POST: the lines of the body, read as they arrive. The caller closes the stream. */
    HttpResponse<Stream<String>> postLines(String path, String json) throws IOException, InterruptedException {
        return http.send(request(path, json), HttpResponse.BodyHandlers.ofLines());
    }

    /** Any method with raw bytes; the answer body is returned whatever the status (the caller maps errors). */
    HttpResponse<byte[]> send(String method, String path, String query, String contentType, byte[] body)
            throws IOException, InterruptedException {
        return http.send(rawRequest(method, path, query, contentType, body), HttpResponse.BodyHandlers.ofByteArray());
    }

    /** As {@link #send}, the answer body as a stream read while it arrives (the caller closes it). */
    HttpResponse<java.io.InputStream> sendStream(String method, String path, String query, String contentType, byte[] body)
            throws IOException, InterruptedException {
        return http.send(rawRequest(method, path, query, contentType, body), HttpResponse.BodyHandlers.ofInputStream());
    }

    private HttpRequest rawRequest(String method, String path, String query, String contentType, byte[] body) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url(path, query)))
                .method(method, body == null || body.length == 0 ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(body));
        if (contentType != null && !contentType.isBlank()) {
            b.header("Content-Type", contentType);
        }
        auth(b);
        if (organization != null && !organization.isBlank()) {
            b.header("OpenAI-Organization", organization);
        }
        if (timeout != null) {
            b.timeout(timeout);
        }
        return b.build();
    }

    private HttpRequest request(String path, String json) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url(path, null)))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        auth(b);
        if (organization != null && !organization.isBlank()) {
            b.header("OpenAI-Organization", organization);
        }
        if (timeout != null) {
            b.timeout(timeout);
        }
        return b.build();
    }

    /**
     * The LLMate exception of a non-2xx answer: 429 is a rate limit (with {@code Retry-After} in seconds when given),
     * 401 / 403 are authentication errors, others carry the status so that the router classifies them as today.
     */
    static LlmException httpError(String provider, int status, List<String> retryAfterHeader, String body) {
        String msg = message(body);
        Duration retryAfter = retryAfterHeader == null || retryAfterHeader.isEmpty() ? null
                : seconds(retryAfterHeader.get(0));
        String full = "[" + provider + "] HTTP " + status + ": " + msg;
        if (status == 429) {
            return new LlmRateLimitException(full, retryAfter, null).withUpstreamBody(body);
        }
        if (status == 401 || status == 403) {
            return new LlmAuthException(full).withUpstreamBody(body);
        }
        return new LlmProviderException(provider, "HTTP " + status + ": " + msg, status,
                LlmFailureKind.fromStatus(status), retryAfter, null).withUpstreamBody(body);
    }

    /** {@code error.message} of an OpenAI error body, or the (shortened) body itself. */
    static String message(String body) {
        if (body == null || body.isBlank()) {
            return "empty body";
        }
        try {
            Object err = OpenAiWireMapper.JSON.readValue(body, java.util.Map.class).get("error");
            if (err instanceof java.util.Map<?, ?> m && m.get("message") instanceof String s) {
                return s;
            }
        } catch (IOException ignored) {
            // not JSON: fall through to the raw body
        }
        return body.length() > 500 ? body.substring(0, 500) + "..." : body;
    }

    static Duration seconds(String v) {
        try {
            return Duration.ofSeconds(Long.parseLong(v.trim()));
        } catch (NumberFormatException e) {
            return null; // HTTP-date form is not parsed; the router uses its own backoff
        }
    }
}
