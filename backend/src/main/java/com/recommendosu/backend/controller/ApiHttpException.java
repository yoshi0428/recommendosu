package com.recommendosu.backend.controller;

import org.springframework.http.HttpStatus;

/** Runtime exception carrying an explicit HTTP status and error detail for {@link GlobalExceptionHandler}. */
public final class ApiHttpException extends RuntimeException {
    private final HttpStatus status;

    /**
     * Creates an HTTP error exception.
     *
     * @param status HTTP status code to return
     * @param detail user-facing error message serialized under {@code detail}
     */
    public ApiHttpException(HttpStatus status, String detail) {
        super(detail);
        this.status = status;
    }

    /**
     * Returns the HTTP status code associated with this error.
     *
     * @return HTTP status
     */
    public HttpStatus status() {
        return status;
    }
}
