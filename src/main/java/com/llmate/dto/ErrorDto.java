package com.llmate.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ErrorDto {
    private String error;
    private String message;
    private String hint;
    private Instant timestamp;

    public static ErrorDto of(String error, String message) {
        return new ErrorDto(error, message, null, Instant.now());
    }

    public static ErrorDto of(String error, String message, String hint) {
        return new ErrorDto(error, message, hint, Instant.now());
    }
}
