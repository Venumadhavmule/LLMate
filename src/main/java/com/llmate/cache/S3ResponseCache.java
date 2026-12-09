package com.llmate.cache;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * {@link ResponseCache} on an S3-compatible bucket (AWS S3, MinIO; LiteLLM {@code s3_cache.py}). One object per key
 * ({@code prefix + sha256(key) + ".json"}) holding {@code {"storedAt","expiresAt","value"}}; the TTL is also sent as
 * {@code Expires} and {@code Cache-Control: max-age}. A read ignores expired objects. Requests are signed with AWS
 * Signature V4 by hand (JDK {@link HttpClient}, no SDK dependency) and use path-style addressing. Any network or decoding
 * error is a miss / a dropped write, never an error for the request. {@link #size()} is not tracked and returns 0.
 */
public class S3ResponseCache<V> implements ResponseCache<V> {

    private static final Logger log = LoggerFactory.getLogger(S3ResponseCache.class);
    private static final DateTimeFormatter AMZ_DATE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);

    private final String endpoint;
    private final String bucket;
    private final String prefix;
    private final String region;
    private final String accessKey;
    private final String secretKey;
    private final ObjectMapper mapper;
    private final Class<V> type;
    private final int maxBytes;
    private final LongSupplier nowMs;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public S3ResponseCache(String endpoint, String bucket, String prefix, String region, String accessKey, String secretKey,
                           ObjectMapper mapper, Class<V> type, int maxBytes, LongSupplier nowMs) {
        String ep = endpoint == null || endpoint.isBlank() ? "https://s3." + region + ".amazonaws.com" : endpoint;
        this.endpoint = ep.endsWith("/") ? ep.substring(0, ep.length() - 1) : ep;
        this.bucket = bucket;
        this.prefix = prefix == null ? "" : prefix;
        this.region = region;
        this.accessKey = accessKey;
        this.secretKey = secretKey;
        this.mapper = mapper;
        this.type = type;
        this.maxBytes = maxBytes;
        this.nowMs = nowMs;
    }

    private String objectPath(String key) {
        return "/" + bucket + "/" + prefix + hex(sha256(key.getBytes(StandardCharsets.UTF_8))) + ".json";
    }

    @Override
    public Optional<V> get(String key, Duration maxAge) {
        try {
            HttpResponse<byte[]> r = http.send(signed("GET", objectPath(key), null, null), HttpResponse.BodyHandlers.ofByteArray());
            if (r.statusCode() != 200) {
                return Optional.empty();
            }
            JsonNode root = mapper.readTree(r.body());
            long now = nowMs.getAsLong();
            if (now >= root.path("expiresAt").asLong(0)) {
                return Optional.empty();
            }
            if (maxAge != null && now - root.path("storedAt").asLong(0) > maxAge.toMillis()) {
                return Optional.empty();
            }
            return Optional.of(mapper.treeToValue(root.get("value"), type));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception e) {
            log.debug("LLMate: S3 cache read failed: {}", e.toString());
            return Optional.empty();
        }
    }

    @Override
    public void put(String key, V value, Duration ttl) {
        try {
            long now = nowMs.getAsLong();
            ObjectNode root = mapper.createObjectNode();
            root.put("storedAt", now);
            root.put("expiresAt", now + ttl.toMillis());
            root.set("value", mapper.valueToTree(value));
            byte[] body = mapper.writeValueAsBytes(root);
            if (body.length > maxBytes) {
                return;
            }
            HttpResponse<Void> r = http.send(signed("PUT", objectPath(key), body, ttl), HttpResponse.BodyHandlers.discarding());
            if (r.statusCode() / 100 != 2) {
                log.debug("LLMate: S3 cache write answered {}", r.statusCode());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.debug("LLMate: S3 cache write failed: {}", e.toString());
        }
    }

    @Override
    public int size() {
        return 0;
    }

    private HttpRequest signed(String method, String path, byte[] body, Duration ttl) throws Exception {
        URI uri = URI.create(endpoint + path);
        Instant now = Instant.ofEpochMilli(nowMs.getAsLong());
        String amz = AMZ_DATE.format(now);
        String day = DAY.format(now);
        String payloadHash = hex(sha256(body == null ? new byte[0] : body));
        String host = uri.getPort() > 0 ? uri.getHost() + ":" + uri.getPort() : uri.getHost();
        String expires = ttl == null ? null : DateTimeFormatter.RFC_1123_DATE_TIME.format(now.plus(ttl).atOffset(ZoneOffset.UTC));
        String cacheControl = ttl == null ? null : "max-age=" + ttl.toSeconds();

        // canonical headers, sorted by name
        StringBuilder ch = new StringBuilder();
        String signedHeaders;
        if (ttl == null) {
            ch.append("host:").append(host).append('\n').append("x-amz-content-sha256:").append(payloadHash).append('\n')
                    .append("x-amz-date:").append(amz).append('\n');
            signedHeaders = "host;x-amz-content-sha256;x-amz-date";
        } else {
            ch.append("cache-control:").append(cacheControl).append('\n').append("expires:").append(expires).append('\n')
                    .append("host:").append(host).append('\n').append("x-amz-content-sha256:").append(payloadHash).append('\n')
                    .append("x-amz-date:").append(amz).append('\n');
            signedHeaders = "cache-control;expires;host;x-amz-content-sha256;x-amz-date";
        }
        String canonical = method + "\n" + uri.getRawPath() + "\n\n" + ch + "\n" + signedHeaders + "\n" + payloadHash;
        String scope = day + "/" + region + "/s3/aws4_request";
        String toSign = "AWS4-HMAC-SHA256\n" + amz + "\n" + scope + "\n" + hex(sha256(canonical.getBytes(StandardCharsets.UTF_8)));
        byte[] k = hmac(("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8), day);
        k = hmac(k, region);
        k = hmac(k, "s3");
        k = hmac(k, "aws4_request");
        String signature = hex(hmac(k, toSign));

        HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10))
                .header("x-amz-content-sha256", payloadHash).header("x-amz-date", amz)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + accessKey + "/" + scope
                        + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature);
        if (ttl != null) {
            b.header("Expires", expires).header("Cache-Control", cacheControl);
        }
        return (body == null ? b.method(method, HttpRequest.BodyPublishers.noBody()) : b.method(method, HttpRequest.BodyPublishers.ofByteArray(body))).build();
    }

    private static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] hmac(byte[] key, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    }

    private static String hex(byte[] b) {
        return HexFormat.of().formatHex(b);
    }
}
