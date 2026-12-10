package com.llmate.openai;

import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * OpenAI Conversations API ({@code /v1/conversations}): durable item lists that {@code POST /v1/responses} reads and
 * extends through its {@code conversation} parameter. Items are kept as typed Responses items ({@code message},
 * {@code function_call}, {@code function_call_output}); anything else is refused.
 */
@RestController
@RequestMapping("/v1/conversations")
public class OpenAiConversationsController {

    private static final Set<String> ITEM_TYPES = Set.of("message", "function_call", "function_call_output");

    private final ConversationStore store;

    public OpenAiConversationsController(ConversationStore store) {
        this.store = store;
    }

    private ConversationStore.Conversation conv(String id) {
        return store.load(id).orElseThrow(() -> new OpenAiController.OpenAiNotFound("Conversation with id '" + id + "' not found.", "conversation_id"));
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> b = body == null ? Map.of() : body;
        return ConversationStore.object(store.create(metadata(b.get("metadata")), withIds(b.get("items"))));
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable String id) {
        return ConversationStore.object(conv(id));
    }

    @PostMapping("/{id}")
    public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> body) {
        ConversationStore.Conversation c = conv(id);
        if (!(body.get("metadata") instanceof Map<?, ?>)) {
            throw new OpenAiController.OpenAiBadRequest("'metadata' is a required property", "metadata", "missing_required_parameter");
        }
        ConversationStore.Conversation n = new ConversationStore.Conversation(c.id(), c.createdAt(), metadata(body.get("metadata")), c.items());
        store.save(n);
        return ConversationStore.object(n);
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        conv(id);
        store.delete(id);
        return Map.of("id", id, "object", "conversation.deleted", "deleted", true);
    }

    @PostMapping("/{id}/items")
    public Map<String, Object> addItems(@PathVariable String id, @RequestBody Map<String, Object> body) {
        ConversationStore.Conversation c = conv(id);
        List<Map<String, Object>> added = withIds(body.get("items"));
        if (added.isEmpty()) {
            throw new OpenAiController.OpenAiBadRequest("'items' is a required property", "items", "missing_required_parameter");
        }
        c.items().addAll(added);
        store.save(c);
        return list(added, false);
    }

    @GetMapping("/{id}/items")
    public Map<String, Object> items(@PathVariable String id, @RequestParam(defaultValue = "20") int limit,
            @RequestParam(defaultValue = "desc") String order, @RequestParam(required = false) String after) {
        List<Map<String, Object>> all = new ArrayList<>(conv(id).items());
        if ("desc".equalsIgnoreCase(order)) {
            Collections.reverse(all);
        }
        if (after != null) {
            int i = indexOf(all, after);
            if (i < 0) {
                throw new OpenAiController.OpenAiBadRequest("Item with id '" + after + "' not found.", "after", null);
            }
            all = new ArrayList<>(all.subList(i + 1, all.size()));
        }
        int n = Math.max(1, Math.min(limit, 100));
        return list(all.subList(0, Math.min(n, all.size())), all.size() > n);
    }

    @GetMapping("/{id}/items/{itemId}")
    public Map<String, Object> item(@PathVariable String id, @PathVariable String itemId) {
        List<Map<String, Object>> all = conv(id).items();
        int i = indexOf(all, itemId);
        if (i < 0) {
            throw new OpenAiController.OpenAiNotFound("Item with id '" + itemId + "' not found.", "item_id");
        }
        return all.get(i);
    }

    @DeleteMapping("/{id}/items/{itemId}")
    public Map<String, Object> deleteItem(@PathVariable String id, @PathVariable String itemId) {
        ConversationStore.Conversation c = conv(id);
        int i = indexOf(c.items(), itemId);
        if (i < 0) {
            throw new OpenAiController.OpenAiNotFound("Item with id '" + itemId + "' not found.", "item_id");
        }
        c.items().remove(i);
        store.save(c);
        return ConversationStore.object(c);
    }

    private static int indexOf(List<Map<String, Object>> items, String id) {
        for (int i = 0; i < items.size(); i++) {
            if (id.equals(items.get(i).get("id"))) {
                return i;
            }
        }
        return -1;
    }

    private static Map<String, Object> list(List<Map<String, Object>> page, boolean more) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("object", "list");
        out.put("data", new ArrayList<>(page));
        out.put("first_id", page.isEmpty() ? null : page.get(0).get("id"));
        out.put("last_id", page.isEmpty() ? null : page.get(page.size() - 1).get("id"));
        out.put("has_more", more);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> metadata(Object o) {
        return o instanceof Map<?, ?> m ? new LinkedHashMap<>((Map<String, Object>) m) : Map.of();
    }

    /** Items as accepted on input, normalised (typed, with an id and a content-part array). */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> withIds(Object items) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!(items instanceof List<?> l)) {
            return out;
        }
        for (Object o : l) {
            if (!(o instanceof Map<?, ?> raw)) {
                throw new OpenAiController.OpenAiBadRequest("'items' must be objects", "items", null);
            }
            Map<String, Object> m = new LinkedHashMap<>((Map<String, Object>) raw);
            String type = m.get("type") instanceof String t ? t : "message";
            if (!ITEM_TYPES.contains(type)) {
                throw new OpenAiController.OpenAiBadRequest("item type '" + type + "' is not supported", "items", "unsupported_parameter");
            }
            m.put("type", type);
            if (!(m.get("id") instanceof String)) {
                m.put("id", (switch (type) { case "message" -> "msg_"; case "function_call" -> "fc_"; default -> "fco_"; })
                        + UUID.randomUUID().toString().replace("-", ""));
            }
            if ("message".equals(type) && m.get("content") instanceof String text) {
                m.put("content", List.of(Map.of("type", "assistant".equals(m.get("role")) ? "output_text" : "input_text", "text", text)));
            }
            out.add(m);
        }
        return out;
    }
}
