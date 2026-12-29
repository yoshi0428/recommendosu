package com.recommendosu.backend.web;

import com.recommendosu.backend.auth.OsuOAuthService;
import com.recommendosu.backend.player.ScoreCollector;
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

/** Translates controller exceptions into uniform JSON {@link ErrorResponse} payloads. */
// Scoped to our backend package so Springdoc's own OpenAPI/Swagger endpoints are never intercepted.
@RestControllerAdvice(basePackages = "com.recommendosu.backend")
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ApiHttpException.class)
    public ResponseEntity<ErrorResponse> handleApiHttp(ApiHttpException exc) {
        return ResponseEntity.status(exc.status()).body(new ErrorResponse(exc.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ErrorResponse> handleBadRequest(IllegalArgumentException exc) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(new ErrorResponse(exc.getMessage()));
    }

    @ExceptionHandler({NoSuchElementException.class, ScoreCollector.PlayerNotFoundException.class})
    public ResponseEntity<ErrorResponse> handleNotFound(RuntimeException exc) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new ErrorResponse(exc.getMessage()));
    }

    @ExceptionHandler(OsuOAuthService.OsuAuthorizationRevokedException.class)
    public ResponseEntity<ErrorResponse> handleRevoked(OsuOAuthService.OsuAuthorizationRevokedException exc) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(new ErrorResponse(exc.getMessage()));
    }

    @ExceptionHandler(OsuApiClient.OsuApiException.class)
    public ResponseEntity<ErrorResponse> handleUpstream(OsuApiClient.OsuApiException exc) {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(new ErrorResponse("Failed to communicate with osu!."));
    }

    @ExceptionHandler({
            MissingRequestHeaderException.class,
            MissingServletRequestParameterException.class,
            MethodArgumentTypeMismatchException.class,
            HttpMessageNotReadableException.class
    })
    public ResponseEntity<ErrorResponse> handleValidation(Exception exc) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).body(new ErrorResponse(exc.getMessage()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleGeneric(Exception exc) {
        log.error("Unhandled backend exception", exc);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(new ErrorResponse("Internal server error."));
    }
}
