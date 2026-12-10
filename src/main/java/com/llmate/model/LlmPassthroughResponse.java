package com.llmate.model;

/** The upstream answer of a forwarded call: status (2xx here, errors are raised), content type and bytes. */
public record LlmPassthroughResponse(int status, String contentType, byte[] body) {
}
