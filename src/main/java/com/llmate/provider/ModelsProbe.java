package com.llmate.provider;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Health probe of an OpenAI-style endpoint: {@code GET {baseUrl}/models} (LiteLLM's cheap deployment check). Reachable
 * and not a server error / rejected key = healthy; a missing {@code /models} (404, 405) still proves the server is up.
 */
public final class ModelsProbe {

    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private ModelsProbe() {
    }

    public static boolean isUp(String baseUrl, String apiKey, Duration timeout) {
        return isUp(baseUrl, "models", apiKey, false, timeout);
    }

    /** Anthropic: {@code GET {baseUrl}/v1/models} with {@code x-api-key} and {@code anthropic-version}. */
    public static boolean isUpAnthropic(String baseUrl, String apiKey, Duration timeout) {
        return isUp(baseUrl, "v1/models", apiKey, true, timeout);
    }

    private static boolean isUp(String baseUrl, String path, String apiKey, boolean anthropic, Duration timeout) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return true; // nothing to probe
        }
        try {
            String base = baseUrl.endsWith("/") ? baseUrl : baseUrl + "/";
            var b = HttpRequest.newBuilder(URI.create(base + path)).timeout(timeout).GET();
            if (anthropic) {
                b.header("anthropic-version", "2023-06-01");
            }
            if (apiKey != null && !apiKey.isBlank()) {
                if (anthropic) {
                    b.header("x-api-key", apiKey);
                } else {
                    b.header("Authorization", "Bearer " + apiKey);
                }
            }
            int status = CLIENT.send(b.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
            return status < 500 && status != 401 && status != 403 && status != 429;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        }
    }
}
