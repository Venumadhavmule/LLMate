package com.llmate.provider;

import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.model.LlmToolCall;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.content.Media;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.util.MimeType;
import org.springframework.util.MimeTypeUtils;

import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/** Messages (tool calls, tool results, images) and tool definitions of a request, mapped to Spring AI for OpenAI-style providers. */
public final class OpenAiChatSupport {

    private OpenAiChatSupport() {
    }

    public static List<Message> messages(LlmChatRequest req) {
        List<Message> msgs = new ArrayList<>();
        for (LlmMessage m : req.getMessages()) {
            String text = m.getContent() == null ? "" : m.getContent();
            switch (m.getRole()) {
                case SYSTEM -> msgs.add(new SystemMessage(text));
                case ASSISTANT -> {
                    if (m.hasToolCalls()) {
                        msgs.add(AssistantMessage.builder().content(text).toolCalls(m.getToolCalls().stream()
                                .map(c -> new AssistantMessage.ToolCall(c.id(), "function", c.name(), c.arguments()))
                                .toList()).build());
                    } else {
                        msgs.add(new AssistantMessage(text));
                    }
                }
                case TOOL -> msgs.add(ToolResponseMessage.builder().responses(List.of(
                        new ToolResponseMessage.ToolResponse(m.getToolCallId(), "", text))).build());
                default -> {
                    if (m.hasImages() || m.hasAudio() || m.hasFiles()) {
                        List<Media> parts = new ArrayList<>();
                        if (m.hasImages()) {
                            m.getImages().forEach(u -> parts.add(media(u)));
                        }
                        if (m.hasAudio()) {
                            m.getAudio().forEach(u -> parts.add(media(u)));
                        }
                        if (m.hasFiles()) {
                            m.getFiles().forEach(f -> {
                                Media doc = fileMedia(f);
                                if (doc != null) {
                                    parts.add(doc);
                                }
                            });
                        }
                        msgs.add(UserMessage.builder().text(text).media(parts).build());
                    } else {
                        msgs.add(new UserMessage(text));
                    }
                }
            }
        }
        return msgs;
    }

    static Media media(String url) {
        if (url.startsWith("data:")) {
            int comma = url.indexOf(',');
            String head = url.substring(5, comma < 0 ? url.length() : comma);
            String mime = head.split(";")[0];
            byte[] data = Base64.getDecoder().decode(url.substring(comma + 1));
            return Media.builder().mimeType(mime.isEmpty() ? MimeTypeUtils.IMAGE_PNG : MimeType.valueOf(mime)).data(data).build();
        }
        String lower = url.toLowerCase(java.util.Locale.ROOT);
        MimeType type = lower.contains(".jpg") || lower.contains(".jpeg") ? MimeTypeUtils.IMAGE_JPEG
                : lower.contains(".gif") ? MimeTypeUtils.IMAGE_GIF
                : lower.contains(".webp") ? MimeType.valueOf("image/webp") : MimeTypeUtils.IMAGE_PNG;
        return Media.builder().mimeType(type).data(URI.create(url)).build();
    }

    /**
     * An OpenAI {@code file} part with inline data as media: {@code file_data} is a data URL (or bare base64, then
     * {@code format}, else PDF), named after {@code filename}. Spring AI sends a PDF as an OpenAI {@code file} part and
     * as an Anthropic {@code document} block (LiteLLM {@code anthropic_process_openai_file_message}). Null for a
     * part that only names an uploaded file ({@code file_id}): only wire deployments can send those.
     */
    public static Media fileMedia(Map<String, Object> file) {
        if (!(file.get("file_data") instanceof String data) || data.isEmpty()) {
            return null;
        }
        String url = data.startsWith("data:") ? data
                : "data:" + (file.get("format") instanceof String f && !f.isBlank() ? f : "application/pdf") + ";base64," + data;
        int comma = url.indexOf(',');
        String mime = url.substring(5, comma < 0 ? url.length() : comma).split(";")[0];
        Media.Builder b = Media.builder().mimeType(MimeType.valueOf(mime.isEmpty() ? "application/pdf" : mime))
                .data(Base64.getDecoder().decode(url.substring(comma + 1)));
        if (file.get("filename") instanceof String n && !n.isBlank()) {
            b.name(n);
        }
        return b.build();
    }

    /** Adds the headers of {@code providerOptions.http_headers} (e.g. the session affinity header) to the upstream call. */
    public static void applyHeaders(OpenAiChatOptions.Builder opts, LlmChatRequest req) {
        if (req.getProviderOptions() != null && req.getProviderOptions().get("http_headers") instanceof java.util.Map<?, ?> m
                && !m.isEmpty()) {
            java.util.Map<String, String> h = new java.util.LinkedHashMap<>();
            m.forEach((k, v) -> h.put(String.valueOf(k), String.valueOf(v)));
            opts.customHeaders(h);
        }
    }

    /** {@code providerOptions.n} > 1: asks the provider for several choices (OpenAI {@code n}). */
    public static void applyN(OpenAiChatOptions.Builder opts, LlmChatRequest req) {
        if (req.getProviderOptions() != null && req.getProviderOptions().get("n") instanceof Number n && n.intValue() > 1) {
            opts.n(n.intValue());
        }
    }

    /** The OpenAI sampling / behaviour fields the {@code /v1} controller forwards in {@code providerOptions}. */
    @SuppressWarnings("unchecked")
    public static void applyPassthrough(OpenAiChatOptions.Builder opts, LlmChatRequest req) {
        java.util.Map<String, Object> o = req.getProviderOptions();
        if (o == null) {
            return;
        }
        if (o.get("frequency_penalty") instanceof Number v) opts.frequencyPenalty(v.doubleValue());
        if (o.get("presence_penalty") instanceof Number v) opts.presencePenalty(v.doubleValue());
        if (o.get("logit_bias") instanceof java.util.Map<?, ?> m) {
            java.util.Map<String, Integer> bias = new java.util.LinkedHashMap<>();
            m.forEach((k, v) -> { if (v instanceof Number x) bias.put(String.valueOf(k), x.intValue()); });
            opts.logitBias(bias);
        }
        if (o.get("logprobs") instanceof Boolean v) opts.logprobs(v);
        if (o.get("top_logprobs") instanceof Number v) opts.topLogprobs(v.intValue());
        if (o.get("parallel_tool_calls") instanceof Boolean v) opts.parallelToolCalls(v);
        if (o.get("service_tier") instanceof String v) opts.serviceTier(v);
        if (o.get("verbosity") instanceof String v) opts.verbosity(v);
        if (o.get("prompt_cache_key") instanceof String v) opts.promptCacheKey(v);
    }

    /** All choices of a response (one per generation, with its own tool calls and finish reason). */
    public static List<com.llmate.model.LlmChoice> choices(org.springframework.ai.chat.model.ChatResponse spring) {
        List<com.llmate.model.LlmChoice> out = new java.util.ArrayList<>();
        int i = 0;
        for (var g : spring.getResults()) {
            String text = g.getOutput() == null || g.getOutput().getText() == null ? "" : g.getOutput().getText();
            com.llmate.model.LlmMessage m = com.llmate.model.LlmMessage.assistant(text);
            m.setToolCalls(toolCalls(g.getOutput()));
            m.setRefusal(refusal(g.getOutput()));
            String fr = g.getMetadata() == null || g.getMetadata().getFinishReason() == null ? "stop"
                    : g.getMetadata().getFinishReason().toLowerCase(java.util.Locale.ROOT);
            out.add(new com.llmate.model.LlmChoice(i++, m, fr));
        }
        return out;
    }

    /** Sends the request's tool definitions and tool_choice; the model's tool calls are returned, never executed here. */
    public static void applyTools(OpenAiChatOptions.Builder opts, LlmChatRequest req) {
        List<ToolCallback> callbacks = callbacks(req);
        if (callbacks.isEmpty()) {
            return;
        }
        opts.toolCallbacks(callbacks);
        if (req.getToolChoice() != null) {
            opts.toolChoice(req.getToolChoice());
        }
        if (allStrict(req)) {
            opts.strict(true);
        }
    }

    /**
     * True when every function tool asks for {@code strict:true}. Spring AI applies one {@code strict} flag to all
     * tools, so a mix of strict and non-strict tools is sent non-strict.
     */
    static boolean allStrict(LlmChatRequest req) {
        boolean any = false;
        for (Map<String, Object> t : req.getTools()) {
            if (t.get("function") instanceof Map<?, ?> fn && fn.get("name") != null) {
                if (!Boolean.TRUE.equals(fn.get("strict"))) {
                    return false;
                }
                any = true;
            }
        }
        return any;
    }

    /**
     * Normalised OpenAI {@code tool_choice}: {@code auto}, {@code none}, {@code required}, {@code function:<name>} for a named
     * function ({@code {"type":"function","function":{"name":..}}}); null when absent or not understood.
     */
    public static String toolChoiceKind(Object choice) {
        if (choice instanceof String c) {
            String v = c.trim().toLowerCase(java.util.Locale.ROOT);
            return v.equals("auto") || v.equals("none") || v.equals("required") ? v : null;
        }
        if (choice instanceof Map<?, ?> m && m.get("function") instanceof Map<?, ?> fn && fn.get("name") != null) {
            return "function:" + fn.get("name");
        }
        return null;
    }

    /** Stub callbacks carrying the request's OpenAI-format tool definitions (never executed). */
    public static List<ToolCallback> callbacks(LlmChatRequest req) {
        List<ToolCallback> callbacks = new ArrayList<>();
        if (req.getTools() == null) {
            return callbacks;
        }
        for (Map<String, Object> t : req.getTools()) {
            Object f = t.get("function");
            if (!(f instanceof Map<?, ?> fn) || fn.get("name") == null) {
                continue;
            }
            Object params = fn.get("parameters");
            String schema = params == null ? "{\"type\":\"object\",\"properties\":{}}" : toJson(params);
            ToolDefinition def = ToolDefinition.builder().name(fn.get("name").toString())
                    .description(fn.get("description") == null ? "" : fn.get("description").toString())
                    .inputSchema(schema).build();
            callbacks.add(new ToolCallback() {
                @Override
                public ToolDefinition getToolDefinition() {
                    return def;
                }

                @Override
                public String call(String input) {
                    throw new UnsupportedOperationException("tool calls are returned to the caller, not executed");
                }
            });
        }
        return callbacks;
    }

    public static List<LlmToolCall> toolCalls(AssistantMessage out) {
        if (out == null || !out.hasToolCalls()) {
            return null;
        }
        return out.getToolCalls().stream().map(c -> new LlmToolCall(c.id(), c.name(), c.arguments())).toList();
    }

    private static String toJson(Object o) {
        return tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(o);
    }

    /** Assistant message of a Spring AI response, with the tool calls and the refusal the model returned. */
    public static LlmMessage assistant(org.springframework.ai.chat.model.ChatResponse spring, String content) {
        LlmMessage m = LlmMessage.assistant(content);
        if (spring.getResult() != null) {
            m.setToolCalls(toolCalls(spring.getResult().getOutput()));
            m.setRefusal(refusal(spring.getResult().getOutput()));
        }
        return m;
    }

    /**
     * The OpenAI {@code message.refusal} of an assistant message. The OpenAI SDK puts it in the message metadata (empty when
     * the model did not refuse); null when absent.
     */
    public static String refusal(AssistantMessage out) {
        if (out == null || out.getMetadata() == null) {
            return null;
        }
        return out.getMetadata().get("refusal") instanceof String s && !s.isBlank() ? s : null;
    }

}
