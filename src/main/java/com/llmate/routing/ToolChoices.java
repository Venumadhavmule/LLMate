package com.llmate.routing;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * OpenAI {@code tool_choice} checks ported from LiteLLM ({@code utils.validate_chat_completion_tool_choice},
 * {@code litellm_core_utils/allowed_tools_tool_choice.py}): the shape is validated before routing, and an
 * {@code allowed_tools} choice is only sent to OpenAI-speaking targets.
 */
public final class ToolChoices {

    /** LiteLLM {@code CHAT_ALLOWED_TOOLS_LAYOUT}. */
    public static final String CHAT_LAYOUT =
            "{\"type\": \"allowed_tools\", \"allowed_tools\": {\"mode\": \"auto\" | \"required\", \"tools\": [<at least one tool>]}}";
    /** LiteLLM {@code RESPONSES_ALLOWED_TOOLS_LAYOUT}. */
    public static final String RESPONSES_LAYOUT =
            "{\"type\": \"allowed_tools\", \"mode\": \"auto\" | \"required\", \"tools\": [<at least one tool>]}";

    /** LiteLLM {@code HOSTED_TOOL_CHOICE_TYPES}: choices forcing a hosted tool, passed on unchanged. */
    static final Set<String> HOSTED = Set.of("file_search", "tool_search", "web_search", "web_search_preview",
            "web_search_preview_2025_03_11", "computer", "computer_use", "computer_use_preview", "code_interpreter",
            "image_generation", "mcp", "shell", "apply_patch");

    /**
     * Provider types that enforce {@code allowed_tools} (LiteLLM {@code ALLOWED_TOOLS_TOOL_CHOICE_PROVIDERS}: openai,
     * azure, litellm_proxy; an {@code openai-compatible} entry is LiteLLM's {@code openai/} with an {@code api_base}).
     */
    public static final Set<String> ALLOWED_TOOLS_PROVIDER_TYPES = Set.of("openai", "openai-compatible", "azure-openai",
            "openai-passthrough", "azure-openai-passthrough");

    private ToolChoices() {
    }

    /** Thrown for a malformed {@code tool_choice}; the message is LiteLLM's. */
    public static final class InvalidToolChoice extends IllegalArgumentException {
        public InvalidToolChoice(String message) {
            super(message);
        }
    }

    public static boolean isAllowedTools(Object choice) {
        return choice instanceof Map<?, ?> m && "allowed_tools".equals(m.get("type"));
    }

    /**
     * The choice as sent upstream: strings unchanged, {@code {"type":"auto"|"none"|"required"}} as the string, an
     * {@code allowed_tools} choice in the chat layout (the Responses layout and {@code {"type":"function","name":..}}
     * entries are rewritten), hosted-tool and function choices unchanged. Anything else is refused.
     */
    public static Object normalize(Object choice) {
        if (choice == null || choice instanceof String) {
            return choice;
        }
        if (!(choice instanceof Map<?, ?> m)) {
            throw new InvalidToolChoice("Invalid tool choice, tool_choice=" + choice + ". Expecting str, or dict.");
        }
        Object type = m.get("type");
        if (("auto".equals(type) || "none".equals(type) || "required".equals(type)) && !m.containsKey("function")) {
            return type;
        }
        if ("allowed_tools".equals(type)) {
            Map<String, Object> chat = chatLayout(m);
            if (chat == null) {
                throw new InvalidToolChoice("Invalid tool choice, tool_choice=" + choice + ". An allowed_tools tool_choice must be "
                        + CHAT_LAYOUT + " or " + RESPONSES_LAYOUT);
            }
            return chat;
        }
        boolean hosted = type instanceof String s && HOSTED.contains(s);
        // difference: LiteLLM refuses {"type":"custom","custom":{"name":..}}, which the OpenAI spec allows
        boolean custom = "custom".equals(type) && m.get("custom") instanceof Map<?, ?> c && c.get("name") instanceof String;
        if (!hosted && !custom && (type == null || m.get("function") == null)) {
            throw new InvalidToolChoice("Invalid tool choice, tool_choice=" + choice + ". Please ensure tool_choice follows the OpenAI spec");
        }
        return choice;
    }

    /** LiteLLM {@code parse_allowed_tools_tool_choice} then {@code chat_allowed_tools_tool_choice}; null when invalid. */
    private static Map<String, Object> chatLayout(Map<?, ?> m) {
        Object mode;
        Object tools;
        if (m.get("allowed_tools") instanceof Map<?, ?> nested) {
            if (m.size() != 2 || nested.size() != 2) {
                return null;
            }
            mode = nested.get("mode");
            tools = nested.get("tools");
        } else {
            if (m.size() != 3) {
                return null;
            }
            mode = m.get("mode");
            tools = m.get("tools");
        }
        if (!"auto".equals(mode) && !"required".equals(mode) || !(tools instanceof List<?> l) || l.isEmpty()) {
            return null;
        }
        List<Object> out = new ArrayList<>();
        for (Object t : l) {
            if (!(t instanceof Map<?, ?> tm)) {
                return null;
            }
            Object chat = chatTool(tm);
            if (chat == null) {
                return null;
            }
            out.add(chat);
        }
        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("mode", mode);
        inner.put("tools", out);
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("type", "allowed_tools");
        c.put("allowed_tools", inner);
        return c;
    }

    /** LiteLLM {@code _chat_allowed_tool}: {@code {"type":"function","name":"f"}} becomes {@code {"type":"function","function":{"name":"f"}}}. */
    private static Object chatTool(Map<?, ?> t) {
        Object type = t.get("type");
        if (!"function".equals(type) && !"custom".equals(type)) {
            return t.get("name") == null || t.get("name") instanceof String ? t : null;
        }
        if (t.containsKey(type)) {
            if (t.containsKey("name")) {
                return null;
            }
            return t.get(type) instanceof Map<?, ?> inner && inner.get("name") != null && !(inner.get("name") instanceof String) ? null : t;
        }
        if (!(t.get("name") instanceof String name)) {
            return null;
        }
        Map<String, Object> c = new LinkedHashMap<>();
        t.forEach((k, v) -> {
            if (!"name".equals(k)) {
                c.put(String.valueOf(k), v);
            }
        });
        c.put(String.valueOf(type), Map.of("name", name));
        return c;
    }
}
