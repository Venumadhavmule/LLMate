package com.llmate.dto;

import java.time.Instant;

public record ErrorDto(
        String error,
        String message,
        String hint,
        Instant timestamp
) {
    public static ErrorDto of(String error, String message) {
        return new ErrorDto(error, message, null, Instant.now());
    }

    public static ErrorDto of(String error, String message, String hint) {
        return new ErrorDto(error, message, hint, Instant.now());
    }
}
