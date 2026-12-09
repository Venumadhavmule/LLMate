package com.llmate.cache;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * {@link ResponseCache} on a directory: one file per key (the SHA-256 of the key), holding
 * {@code {"storedAt":<ms>,"expiresAt":<ms>,"value":<json>}}. Useful for local development without Redis (LiteLLM
 * {@code cache-disk}). Expired entries are dropped when read; when a write brings the directory above
 * {@code maxEntries}, expired files go first, then the oldest by modification time. A file that cannot be read or decoded is a miss;
 * an I/O error on write drops the write (never an error for the request).
 */
public class DiskResponseCache<V> implements ResponseCache<V> {

    private static final Logger log = LoggerFactory.getLogger(DiskResponseCache.class);
    private static final String SUFFIX = ".json";

    private final Path dir;
    private final ObjectMapper mapper;
    private final Class<V> type;
    private final int maxEntries;
    private final int maxBytes;
    private final LongSupplier nowMs;

    public DiskResponseCache(Path dir, ObjectMapper mapper, Class<V> type, int maxEntries, int maxBytes, LongSupplier nowMs) {
        this.dir = dir;
        this.mapper = mapper;
        this.type = type;
        this.maxEntries = Math.max(1, maxEntries);
        this.maxBytes = maxBytes;
        this.nowMs = nowMs;
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot create the cache directory " + dir, e);
        }
    }

    private Path file(String key) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return dir.resolve(HexFormat.of().formatHex(h) + SUFFIX);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public Optional<V> get(String key, Duration maxAge) {
        Path f = file(key);
        try {
            if (!Files.isRegularFile(f)) {
                return Optional.empty();
            }
            JsonNode root = mapper.readTree(Files.readString(f, StandardCharsets.UTF_8));
            long now = nowMs.getAsLong();
            if (now >= root.path("expiresAt").asLong(0)) {
                Files.deleteIfExists(f);
                return Optional.empty();
            }
            if (maxAge != null && now - root.path("storedAt").asLong(0) > maxAge.toMillis()) {
                return Optional.empty();
            }
            return Optional.of(mapper.treeToValue(root.get("value"), type));
        } catch (Exception e) {
            log.debug("LLMate: unreadable disk cache entry {} ignored: {}", f.getFileName(), e.toString());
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
            String text = mapper.writeValueAsString(root);
            if (text.length() > maxBytes) {
                return;
            }
            Path f = file(key);
            Path tmp = Files.createTempFile(dir, "w-", ".tmp");
            Files.writeString(tmp, text, StandardCharsets.UTF_8);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            trim(now);
        } catch (Exception e) {
            log.debug("LLMate: disk cache write failed for {}: {}", key, e.toString());
        }
    }

    /** Keeps the directory at or below {@code maxEntries}: expired files first, then the least recently written. */
    private synchronized void trim(long now) throws IOException {
        List<Path> files;
        try (Stream<Path> s = Files.list(dir)) {
            files = s.filter(p -> p.getFileName().toString().endsWith(SUFFIX)).toList();
        }
        if (files.size() <= maxEntries) {
            return;
        }
        List<Path> live = new java.util.ArrayList<>();
        for (Path p : files) {
            try {
                if (now >= mapper.readTree(Files.readString(p, StandardCharsets.UTF_8)).path("expiresAt").asLong(0)) {
                    Files.deleteIfExists(p);
                    continue;
                }
            } catch (Exception e) {
                Files.deleteIfExists(p);
                continue;
            }
            live.add(p);
        }
        if (live.size() > maxEntries) {
            live.sort(java.util.Comparator.comparingLong(p -> {
                try {
                    return Files.getLastModifiedTime(p).toMillis();
                } catch (IOException e) {
                    return 0L;
                }
            }));
            for (Path p : live.subList(0, live.size() - maxEntries)) {
                Files.deleteIfExists(p);
            }
        }
    }

    @Override
    public int size() {
        try (Stream<Path> s = Files.list(dir)) {
            return (int) s.filter(p -> p.getFileName().toString().endsWith(SUFFIX)).count();
        } catch (IOException e) {
            return 0;
        }
    }
}
