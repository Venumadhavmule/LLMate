package com.llmate.model;

import java.util.function.Function;

/**
 * An OpenAI endpoint call forwarded as is to a wire deployment.
 *
 * @param method      HTTP method
 * @param path        path after {@code /v1}, starting with {@code /} (for example {@code /files/file-1})
 * @param query       raw query string without {@code ?}, or null
 * @param contentType request {@code Content-Type} (multipart boundary included), or null
 * @param body        request body bytes, empty when none
 * @param bodyForModel builds the body with the {@code model} replaced by the resolved deployment model; null when the
 *                     body carries no {@code model}
 * @param stream      relay the upstream body as it arrives ({@link LlmPassthroughResponse#stream()}) instead of buffering it
 */
public record LlmPassthroughRequest(String method, String path, String query, String contentType, byte[] body,
        Function<String, byte[]> bodyForModel, boolean stream) {

    public LlmPassthroughRequest(String method, String path, String query, String contentType, byte[] body,
            Function<String, byte[]> bodyForModel) {
        this(method, path, query, contentType, body, bodyForModel, false);
    }

    /** The same call with the body for the model of the deployment that serves it. */
    public LlmPassthroughRequest forModel(String model) {
        return bodyForModel == null || model == null ? this
                : new LlmPassthroughRequest(method, path, query, contentType, bodyForModel.apply(model), null, stream);
    }
}
