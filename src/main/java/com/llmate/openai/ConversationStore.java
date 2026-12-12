package com.llmate.openai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmate.store.GuardedStore;
import com.llmate.store.InMemorySharedStore;
import com.llmate.store.SharedStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Conversations of the OpenAI Conversations API in the {@link SharedStore} (key {@code openai:conversation:{id}},
 * one JSON document per conversation, 30 days since the last write). Reads-modify-writes are not atomic: two
 * concurrent writers to the same conversation can lose an update.
 */
@Component
public class ConversationStore {

    /** A conversation and its items in creation order. */
    public record Conversation(String id, long createdAt, Map<String, Object> metadata, List<Map<String, Object>> items) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration TTL = Duration.ofDays(30);

    private final SharedStore store;

    @Autowired
    public ConversationStore(ObjectProvider<GuardedStore> store) {
        this(store.getIfAvailable() != null ? (SharedStore) store.getIfAvailable() : new InMemorySharedStore());
    }

    public ConversationStore(SharedStore store) {
        this.store = store;
    }

    public ConversationStore() {
        this(new InMemorySharedStore());
    }

    private static String key(String id) {
        return "openai:conversation:" + id;
    }

    public Conversation create(Map<String, Object> metadata, List<Map<String, Object>> items) {
        Conversation c = new Conversation("conv_" + UUID.randomUUID().toString().replace("-", ""),
                System.currentTimeMillis() / 1000, metadata == null ? Map.of() : metadata, new ArrayList<>(items));
        save(c);
        return c;
    }

    public Optional<Conversation> load(String id) {
        return store.get(key(id)).map(s -> {
            try {
                return MAPPER.readValue(s, new TypeReference<Conversation>() { });
            } catch (JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    public void save(Conversation c) {
        try {
            store.set(key(c.id()), MAPPER.writeValueAsString(c), TTL);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public boolean delete(String id) {
        return store.delete(key(id));
    }

    /** The conversation as the API object. */
    public static Map<String, Object> object(Conversation c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", c.id());
        m.put("object", "conversation");
        m.put("created_at", c.createdAt());
        m.put("metadata", c.metadata());
        return m;
    }
}
