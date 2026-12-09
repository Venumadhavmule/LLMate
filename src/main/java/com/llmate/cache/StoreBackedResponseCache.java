package com.llmate.cache;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.llmate.store.SharedStore;
import com.llmate.store.SharedStoreException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * {@link ResponseCache} on a {@link SharedStore} (Redis, JDBC...), shared by every instance. The stored text is
 * {@code {"storedAt":<ms>,"value":<json>}}: the timestamp serves {@code s-maxage}, the store's own ttl serves expiry.
 * A store failure is a miss on reads and a dropped write on puts (never an error for the request); an entry that does not
 * decode is a miss. Entries above {@code maxBytes} are not stored (images and audio can be large).
 */
public class StoreBackedResponseCache<V> implements ResponseCache<V> {

    private static final Logger log = LoggerFactory.getLogger(StoreBackedResponseCache.class);

    private final SharedStore store;
    private final ObjectMapper mapper;
    private final Class<V> type;
    private final String prefix;
    private final int maxBytes;
    private final LongSupplier nowMs;

    public StoreBackedResponseCache(SharedStore store, ObjectMapper mapper, Class<V> type, String prefix, int maxBytes,
                                    LongSupplier nowMs) {
        this.store = store;
        this.mapper = mapper;
        this.type = type;
        this.prefix = prefix == null ? "" : prefix;
        this.maxBytes = maxBytes;
        this.nowMs = nowMs;
    }

    @Override
    public Optional<V> get(String key, Duration maxAge) {
        String text;
        try {
            Optional<String> raw = store.get(prefix + key);
            if (raw.isEmpty()) {
                return Optional.empty();
            }
            text = raw.get();
        } catch (SharedStoreException e) {
            return Optional.empty();
        }
        try {
            JsonNode root = mapper.readTree(text);
            if (maxAge != null && nowMs.getAsLong() - root.path("storedAt").asLong(0) > maxAge.toMillis()) {
                return Optional.empty();
            }
            return Optional.of(mapper.treeToValue(root.get("value"), type));
        } catch (Exception e) {
            log.debug("LLMate: undecodable cache entry {} ignored: {}", key, e.toString());
            return Optional.empty();
        }
    }

    @Override
    public void put(String key, V value, Duration ttl) {
        try {
            ObjectNode root = mapper.createObjectNode();
            root.put("storedAt", nowMs.getAsLong());
            root.set("value", mapper.valueToTree(value));
            String text = mapper.writeValueAsString(root);
            if (text.length() > maxBytes) {
                log.debug("LLMate: cache entry {} is {} chars, over the {} limit, not stored", key, text.length(), maxBytes);
                return;
            }
            store.set(prefix + key, text, ttl);
        } catch (SharedStoreException e) {
            // a dropped write only costs a future miss
        } catch (Exception e) {
            log.warn("LLMate: cache entry {} could not be encoded: {}", key, e.toString());
        }
    }

    /** The store keeps the entries and does not count them cheaply: always 0. */
    @Override
    public int size() {
        return 0;
    }
}
