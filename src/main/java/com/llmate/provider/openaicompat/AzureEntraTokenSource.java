package com.llmate.provider.openaicompat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmate.exception.LlmAuthException;
import com.llmate.routing.Deployment;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Bearer token of an Azure deployment that authenticates with Entra ID instead of an {@code api-key}
 * (LiteLLM {@code azure_ad_token} / {@code azure_ad_token_provider}).
 *
 * <p>Two sources: a static token ({@code azure-ad-token}), or a client-credentials grant against
 * {@code {login-url}/{tenant}/oauth2/v2.0/token} ({@code azure-ad.tenant-id}, {@code azure-ad.client-id},
 * {@code azure-ad.client-secret}). The fetched token is cached until five minutes before it expires.
 * Plain HTTP, no Azure SDK.
 */
public final class AzureEntraTokenSource implements Supplier<String> {

  public static final String SCOPE = "https://cognitiveservices.azure.com/.default";
  public static final String DEFAULT_LOGIN_URL = "https://login.microsoftonline.com";
  static final Duration REFRESH_MARGIN = Duration.ofMinutes(5);

  private static final ObjectMapper JSON = new ObjectMapper();
  /** One source per credential set, so the chat, embedding and image clients of a deployment share one token. */
  private static final Map<String, AzureEntraTokenSource> SHARED = new ConcurrentHashMap<>();

  private final String staticToken;
  private final String tokenUrl;
  private final String clientId;
  private final String clientSecret;
  private final HttpClient http;
  private String cached;
  private Instant expiresAt = Instant.MIN;

  private AzureEntraTokenSource(String staticToken, String tokenUrl, String clientId, String clientSecret) {
    this.staticToken = staticToken;
    this.tokenUrl = tokenUrl;
    this.clientId = clientId;
    this.clientSecret = clientSecret;
    this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
  }

  /** Whether the deployment carries Entra ID options (and so no {@code api-key}). */
  public static boolean isEntra(Deployment d) {
    return d.options().containsKey(Deployment.AZURE_AD_TOKEN) || d.options().containsKey(Deployment.AZURE_AD_CLIENT_ID);
  }

  /** The shared token source of an Entra deployment; {@code null} when the deployment has no Entra options. */
  public static AzureEntraTokenSource forDeployment(Deployment d) {
    Map<String, String> o = d.options();
    if (o.containsKey(Deployment.AZURE_AD_TOKEN)) {
      String t = o.get(Deployment.AZURE_AD_TOKEN);
      return SHARED.computeIfAbsent("static|" + t, k -> new AzureEntraTokenSource(t, null, null, null));
    }
    if (!o.containsKey(Deployment.AZURE_AD_CLIENT_ID)) {
      return null;
    }
    String login = o.getOrDefault(Deployment.AZURE_AD_LOGIN_URL, DEFAULT_LOGIN_URL);
    String url = login.replaceAll("/+$", "") + "/" + o.get(Deployment.AZURE_AD_TENANT_ID) + "/oauth2/v2.0/token";
    String client = o.get(Deployment.AZURE_AD_CLIENT_ID);
    String secret = o.get(Deployment.AZURE_AD_CLIENT_SECRET);
    return SHARED.computeIfAbsent("client|" + url + "|" + client + "|" + secret,
        k -> new AzureEntraTokenSource(null, url, client, secret));
  }

  /** The bearer token to send now, fetched or refreshed when needed. */
  @Override
  public synchronized String get() {
    if (staticToken != null) {
      return staticToken;
    }
    Instant now = Instant.now();
    if (cached == null || !now.isBefore(expiresAt)) {
      fetch(now);
    }
    return cached;
  }

  private void fetch(Instant now) {
    String form = "grant_type=client_credentials"
        + "&client_id=" + enc(clientId) + "&client_secret=" + enc(clientSecret) + "&scope=" + enc(SCOPE);
    HttpRequest req = HttpRequest.newBuilder(URI.create(tokenUrl)).timeout(Duration.ofSeconds(30))
        .header("Content-Type", "application/x-www-form-urlencoded")
        .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8)).build();
    try {
      HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      if (resp.statusCode() != 200) {
        throw new LlmAuthException("Entra ID token request failed: HTTP " + resp.statusCode());
      }
      JsonNode body = JSON.readTree(resp.body());
      String token = body.path("access_token").asText("");
      if (token.isEmpty()) {
        throw new LlmAuthException("Entra ID token response has no access_token");
      }
      long lifetime = body.path("expires_in").asLong(3600);
      cached = token;
      expiresAt = now.plusSeconds(Math.max(0, lifetime)).minus(REFRESH_MARGIN);
    } catch (IOException e) {
      throw new LlmAuthException("Entra ID token request failed: " + e.getMessage(), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new LlmAuthException("Entra ID token request interrupted", e);
    }
  }

  private static String enc(String v) {
    return java.net.URLEncoder.encode(v == null ? "" : v, StandardCharsets.UTF_8);
  }
}
