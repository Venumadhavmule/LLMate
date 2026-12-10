package com.llmate.model;

/**
 * The upstream answer of a forwarded call: status (2xx here, errors are raised), content type and bytes. A relayed
 * stream ({@link LlmPassthroughRequest#stream()}) has no {@code body}: {@code stream} is the upstream body, read as it
 * arrives, and the caller closes it.
 */
public record LlmPassthroughResponse(int status, String contentType, byte[] body, java.io.InputStream stream) {

    public LlmPassthroughResponse(int status, String contentType, byte[] body) {
        this(status, contentType, body, null);
    }
}
