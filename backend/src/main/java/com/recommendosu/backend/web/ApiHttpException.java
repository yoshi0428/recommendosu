package com.recommendosu.backend.web;

import org.springframework.http.HttpStatus;

public final class ApiHttpException extends RuntimeException {
    private final HttpStatus status;

    public ApiHttpException(HttpStatus status, String detail) {
        super(detail);
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }
}
