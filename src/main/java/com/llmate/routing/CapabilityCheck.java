package com.llmate.routing;

import com.llmate.exception.LlmFailureKind;
import com.llmate.exception.LlmProviderException;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Pre-call capability filter (LiteLLM {@code pre_call_checks} for vision / tools / response schema). A target whose
 * catalogue entry says it cannot do what the request needs is not called; a model absent from the catalogue is allowed.
 * Raises a 400 {@code UNSUPPORTED_PARAMS} naming the missing capabilities.
 */
public final class CapabilityCheck {

    private CapabilityCheck() {
    }

    /** Capabilities the request needs but the model lacks; empty when fine. */
    public static List<String> missing(LlmChatRequest r, ModelCatalog.Info info) {
        List<String> out = new ArrayList<>();
        if (info == null) {
            return out;
        }
        if (!info.vision() && r.getMessages().stream().anyMatch(LlmMessage::hasImages)) {
            out.add("vision");
        }
        if (Boolean.FALSE.equals(info.audioInput()) && r.getMessages().stream().anyMatch(LlmMessage::hasAudio)) {
            out.add("audio");
        }
        if (Boolean.FALSE.equals(info.videoInput()) && r.getMessages().stream().anyMatch(LlmMessage::hasVideo)) {
            out.add("video");
        }
        if (!info.tools() && r.getTools() != null && !r.getTools().isEmpty()) {
            out.add("tools");
        }
        if (!info.json() && "json_schema".equals(r.getResponseFormat())) {
            out.add("response_schema");
        }
        if (Boolean.FALSE.equals(info.reasoning()) && r.getReasoningEffort() != null) {
            out.add("reasoning");
        }
        return out;
    }

    /** A copy of {@code r} without what the model lacks (the names come from {@link #missing}). */
    public static LlmChatRequest drop(LlmChatRequest r, List<String> missing) {
        LlmChatRequest c = r.withProviderAndModel(r.getProvider(), r.getModel());
        if (missing.contains("vision")) {
            c.setMessages(r.getMessages().stream().map(m -> !m.hasImages() ? m
                    : new LlmMessage(m.getRole(), m.getContent(), m.getToolCalls(), m.getToolCallId(), null, m.getAudio(), m.getVideo())).toList());
        }
        if (missing.contains("audio")) {
            c.setMessages(c.getMessages().stream().map(m -> !m.hasAudio() ? m
                    : new LlmMessage(m.getRole(), m.getContent(), m.getToolCalls(), m.getToolCallId(), m.getImages(), null, m.getVideo())).toList());
        }
        if (missing.contains("video")) {
            c.setMessages(c.getMessages().stream().map(m -> !m.hasVideo() ? m
                    : new LlmMessage(m.getRole(), m.getContent(), m.getToolCalls(), m.getToolCallId(), m.getImages(), m.getAudio(), null)).toList());
        }
        if (missing.contains("tools")) {
            c.setTools(null);
            c.setToolChoice(null);
        }
        if (missing.contains("response_schema")) {
            c.setResponseFormat(null);
            c.setResponseSchema(null);
        }
        if (missing.contains("reasoning")) {
            c.setReasoningEffort(null);
        }
        return c;
    }

    public static void check(LlmChatRequest routed, String provider, String model, Optional<ModelCatalog.Info> info) {
        List<String> missing = missing(routed, info.orElse(null));
        if (!missing.isEmpty()) {
            throw new LlmProviderException(provider, "HTTP 400: " + model + " does not support " + String.join(", ", missing),
                    400, LlmFailureKind.UNSUPPORTED_PARAMS, null, null);
        }
    }
}
