package com.astral.business.ai;

import org.springframework.http.HttpStatus;

import java.util.LinkedHashMap;
import java.util.Map;

final class AiException extends RuntimeException {
    final HttpStatus status;
    private final String code;

    AiException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    static AiException invalid(String message) {
        return new AiException(HttpStatus.BAD_REQUEST, "AI_INVALID_REQUEST", message);
    }

    static AiException conflict(String message) {
        return new AiException(HttpStatus.CONFLICT, "AI_SESSION_CONFLICT", message);
    }

    Map<String, String> body() {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", getMessage());
        return body;
    }
}
