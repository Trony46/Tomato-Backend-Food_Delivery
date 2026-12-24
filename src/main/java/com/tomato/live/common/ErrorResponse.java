package com.tomato.live.common;

import java.time.Instant;

/**
 * Single consistent error format across the entire Tomato Live API.
 */
public record ErrorResponse(ErrorBody error) {

    public record ErrorBody(String code, String message, Object details, Instant timestamp) {}

    public static ErrorResponse of(String code, String message, Object details) {
        return new ErrorResponse(new ErrorBody(code, message, details, Instant.now()));
    }
}
