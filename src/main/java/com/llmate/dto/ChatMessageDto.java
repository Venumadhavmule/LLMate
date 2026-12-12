package com.llmate.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.llmate.model.LlmMessage;
import com.llmate.model.LlmToolCall;
import com.llmate.model.MessageRole;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A chat message in the OpenAI wire format: {@code content} is a string or an array of {@code {type:text|image_url|input_audio|video_url|file}}
 * parts, an assistant message may carry {@code tool_calls}, a {@code tool} message a {@code tool_call_id}.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ChatMessageDto {
    private String role;
    private String content;
    @JsonProperty("tool_calls")
    @JsonAlias("toolCalls")
    private List<Map<String, Object>> toolCalls;
    @JsonProperty("tool_call_id")
    @JsonAlias("toolCallId")
    private String toolCallId;
    /** Image URLs extracted from {@code content} parts (not serialised). */
    @JsonIgnore
    private List<String> images;
    /** Audio clips ({@code input_audio} parts) as data URLs (not serialised). */
    @JsonIgnore
    private List<String> audio;
    /** Video URLs ({@code video_url} parts) (not serialised). */
    @JsonIgnore
    private List<String> video;
    /** {@code file} parts: each part's {@code file} object (not serialised). */
    @JsonIgnore
    private List<Map<String, Object>> files;

    public ChatMessageDto(String role, String content) {
        this.role = role;
        this.content = content;
    }

    /** Accepts a plain string or an array of content parts. */
    @JsonProperty("content")
    public void setContentNode(Object node) {
        images = null;
        audio = null;
        video = null;
        files = null;
        if (node == null) {
            content = null;
        } else if (node instanceof String str) {
            content = str;
        } else if (node instanceof List<?> parts) {
            StringBuilder text = new StringBuilder();
            List<String> urls = new ArrayList<>();
            List<String> clips = new ArrayList<>();
            List<String> videos = new ArrayList<>();
            List<Map<String, Object>> docs = new ArrayList<>();
            for (Object o : parts) {
                if (!(o instanceof Map<?, ?> part)) {
                    continue;
                }
                Object type = part.get("type");
                if ("image_url".equals(type)) {
                    Object u = part.get("image_url");
                    Object url = u instanceof Map<?, ?> um ? um.get("url") : u;
                    if (url != null) {
                        urls.add(url.toString());
                    }
                } else if ("video_url".equals(type)) {
                    Object u = part.get("video_url");
                    Object url = u instanceof Map<?, ?> um ? um.get("url") : u;
                    if (url != null) {
                        videos.add(url.toString());
                    }
                } else if ("input_audio".equals(type) && part.get("input_audio") instanceof Map<?, ?> a && a.get("data") != null) {
                    String format = a.get("format") == null ? "wav" : a.get("format").toString().toLowerCase();
                    clips.add("data:audio/" + ("mp3".equals(format) ? "mpeg" : format) + ";base64," + a.get("data"));
                } else if ("file".equals(type) && part.get("file") instanceof Map<?, ?> f
                        && (f.get("file_data") != null || f.get("file_id") != null)) {
                    Map<String, Object> file = new LinkedHashMap<>();
                    f.forEach((k, v) -> file.put(String.valueOf(k), v));
                    docs.add(file);
                } else if (part.get("text") != null) {
                    text.append(part.get("text"));
                }
            }
            content = text.toString();
            images = urls.isEmpty() ? null : urls;
            audio = clips.isEmpty() ? null : clips;
            video = videos.isEmpty() ? null : videos;
            files = docs.isEmpty() ? null : docs;
        } else {
            content = node.toString();
        }
    }

    public LlmMessage toModel() {
        MessageRole r = switch (role != null ? role.toLowerCase() : "user") {
            case "system" -> MessageRole.SYSTEM;
            case "assistant" -> MessageRole.ASSISTANT;
            case "tool" -> MessageRole.TOOL;
            default -> MessageRole.USER;
        };
        List<LlmToolCall> calls = null;
        if (toolCalls != null && !toolCalls.isEmpty()) {
            calls = new ArrayList<>();
            for (Map<String, Object> c : toolCalls) {
                Object f = c.get("function");
                Map<?, ?> fn = f instanceof Map<?, ?> m ? m : Map.of();
                Object args = fn.get("arguments");
                calls.add(new LlmToolCall(str(c.get("id")), str(fn.get("name")), args == null ? "{}" : args.toString()));
            }
        }
        return new LlmMessage(r, content != null ? content : "", calls, toolCallId, images, audio, video, null, files);
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }

    public static ChatMessageDto from(LlmMessage m) {
        ChatMessageDto d = new ChatMessageDto(m.getRole().name().toLowerCase(), m.getContent());
        if (m.hasToolCalls()) {
            d.toolCalls = new ArrayList<>();
            for (LlmToolCall c : m.getToolCalls()) {
                Map<String, Object> fn = new LinkedHashMap<>();
                fn.put("name", c.name());
                fn.put("arguments", c.arguments());
                Map<String, Object> call = new LinkedHashMap<>();
                call.put("id", c.id());
                call.put("type", "function");
                call.put("function", fn);
                d.toolCalls.add(call);
            }
        }
        d.toolCallId = m.getToolCallId();
        return d;
    }
}
