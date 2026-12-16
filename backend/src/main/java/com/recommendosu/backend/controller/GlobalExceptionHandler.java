package com.recommendosu.backend.controller;

import com.recommendosu.backend.auth.OsuOAuthService;
import com.recommendosu.backend.core.ScoreCollector;
import com.recommendosu.backend.osu.OsuApiClient;
import com.recommendosu.shared.dto.ErrorResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.NoSuchElementException;

/**
 * Translates domain, validation, and upstream osu! API exceptions thrown by REST controllers
 * into uniform JSON {@link ErrorResponse} payloads.
 */
// Scoped to our controller package so Springdoc's own OpenAPI/Swagger endpoints are never intercepted.
@RestControllerAdvice(basePackages = "com.recommendosu.backend.controller")
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /**
     * Handles explicit HTTP status exceptions raised by controllers or interceptors.
     *
     * @param exc exception carrying the target HTTP status and user-facing detail
     * @return error response with {@code exc.status()}
     */
    @ExceptionHandler(ApiHttpException.class)
    public ResponseEntity<ErrorResponse> handleApiHttp(ApiHttpException exc) {
        return ResponseEntity.status(exc.status()).body(new ErrorResponse(exc.getMessage()));
    }

    /**
     * Handles validation and argument errors as {@code 400 Bad Request}.
     *
     * @param exc invalid-argument exception
     * @return {@code 400 Bad Request} error response
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ErrorResponse> handleBadRequest(IllegalArgumentException exc) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(new ErrorResponse(exc.getMessage()));
    }

    /**
     * Handles missing catalog/player lookup exceptions as {@code 404 Not Found}.
     *
     * @param exc lookup failure exception
     * @return {@code 404 Not Found} error response
     */
    @ExceptionHandler({NoSuchElementException.class, ScoreCollector.PlayerNotFoundException.class})
    public ResponseEntity<ErrorResponse> handleNotFound(RuntimeException exc) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new ErrorResponse(exc.getMessage()));
    }

    /**
     * Handles expired or revoked osu! OAuth tokens as {@code 401 Unauthorized}.
     *
     * @param exc revoked-authorization exception
     * @return {@code 401 Unauthorized} error response
     */
    @ExceptionHandler(OsuOAuthService.OsuAuthorizationRevokedException.class)
    public ResponseEntity<ErrorResponse> handleRevoked(OsuOAuthService.OsuAuthorizationRevokedException exc) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(new ErrorResponse(exc.getMessage()));
    }

    /**
     * Maps upstream osu! API failures to {@code 502 Bad Gateway} without leaking raw upstream bodies.
     *
     * @param exc upstream osu! API exception
     * @return {@code 502 Bad Gateway} error response
     */
    @ExceptionHandler(OsuApiClient.OsuApiException.class)
    public ResponseEntity<ErrorResponse> handleUpstream(OsuApiClient.OsuApiException exc) {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(new ErrorResponse("Failed to communicate with osu!."));
    }

    /**
     * Maps Spring request-binding failures (missing headers/params, type mismatches, malformed JSON)
     * to {@code 422 Unprocessable Entity}.
     *
     * @param exc Spring MVC binding exception
     * @return {@code 422 Unprocessable Entity} error response
     */
    @ExceptionHandler({
            MissingRequestHeaderException.class,
            MissingServletRequestParameterException.class,
            MethodArgumentTypeMismatchException.class,
            HttpMessageNotReadableException.class
    })
    public ResponseEntity<ErrorResponse> handleValidation(Exception exc) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).body(new ErrorResponse(exc.getMessage()));
    }

    /**
     * Catches all remaining unhandled exceptions and logs them before returning {@code 500 Internal Server Error}.
     *
     * @param exc unexpected exception
     * @return {@code 500 Internal Server Error} error response
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleGeneric(Exception exc) {
        log.error("Unhandled backend exception", exc);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(new ErrorResponse("Internal server error."));
    }
}
