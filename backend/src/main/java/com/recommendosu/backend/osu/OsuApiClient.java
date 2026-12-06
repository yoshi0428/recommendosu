package com.recommendosu.backend.osu;

import com.fasterxml.jackson.databind.JsonNode;
import com.recommendosu.shared.JsonSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleConsumer;
import java.util.function.Supplier;

/** osu! API v2 HTTP client with shared rate limiting, exponential backoff retries, and optional 401 refresh. */
public class OsuApiClient {
    private static final Logger log = LoggerFactory.getLogger(OsuApiClient.class);

    public static final String API_BASE = "https://osu.ppy.sh/api/v2";
    public static final int MAX_RETRIES = 5;
    public static final int BACKOFF_BASE = 2;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final int HTTP_BAD_GATEWAY = 502;

    /** Shared HTTP client pooling TLS connections across osu! API and OAuth token requests. */
    public static final HttpClient SHARED_HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    /** Scheduling priority determining whether requests consume foreground or idle-only background rate-limit tokens. */
    public enum Priority { FOREGROUND, BACKGROUND }

    private sealed interface AttemptOutcome {
        record Success(String body) implements AttemptOutcome {}
        record RetryImmediately() implements AttemptOutcome {}
        record RetryAfterDelay(double delaySeconds, String logMessage) implements AttemptOutcome {}
        record Fail(RuntimeException exception) implements AttemptOutcome {}
    }

    private final Supplier<String> tokenProvider;
    private final Runnable onUnauthorizedHook;
    private final Priority priority;
    private final RateLimiter rateLimiter;
    private final String apiBase;
    private final DoubleConsumer sleeper;

    /**
     * Creates a foreground client using a static user bearer token and {@link RateLimiter#SHARED}.
     *
     * @param accessToken osu! OAuth2 bearer access token
     */
    public OsuApiClient(String accessToken) {
        this(() -> accessToken, null, Priority.FOREGROUND, RateLimiter.SHARED, API_BASE, OsuApiClient::sleep);
    }

    /**
     * Creates a client with a dynamic token supplier and optional HTTP 401 invalidation callback.
     *
     * @param tokenProvider supplies a bearer token before each attempt
     * @param onUnauthorizedHook invoked on HTTP 401 to clear a cached token before retrying (may be {@code null})
     * @param priority foreground or background rate-limit priority
     */
    public OsuApiClient(Supplier<String> tokenProvider, Runnable onUnauthorizedHook, Priority priority) {
        this(tokenProvider, onUnauthorizedHook, priority, RateLimiter.SHARED, API_BASE, OsuApiClient::sleep);
    }

    /**
     * Convenience overload accepting a boolean background flag instead of {@link Priority}.
     *
     * @param tokenProvider supplies a bearer token before each attempt
     * @param onUnauthorizedHook invoked on HTTP 401 before retrying (may be {@code null})
     * @param lowPriority {@code true} for {@link Priority#BACKGROUND}, {@code false} for {@link Priority#FOREGROUND}
     */
    public OsuApiClient(Supplier<String> tokenProvider, Runnable onUnauthorizedHook, boolean lowPriority) {
        this(tokenProvider, onUnauthorizedHook, lowPriority ? Priority.BACKGROUND : Priority.FOREGROUND);
    }

    /**
     * Creates a client with injectable rate limiter, base URL, and sleep function (used by tests).
     *
     * @param accessToken static bearer token
     * @param lowPriority {@code true} for background rate-limit priority
     * @param rateLimiter rate limiter controlling request pacing
     * @param apiBase base URL (e.g. local mock server)
     * @param sleeper sleep callback accepting delay in seconds
     */
    public OsuApiClient(String accessToken, boolean lowPriority, RateLimiter rateLimiter, String apiBase, DoubleConsumer sleeper) {
        this(() -> accessToken, null, lowPriority ? Priority.BACKGROUND : Priority.FOREGROUND, rateLimiter, apiBase, sleeper);
    }

    /**
     * Full constructor allowing complete dependency injection for production and tests.
     *
     * @param tokenProvider supplies a bearer token before each attempt
     * @param onUnauthorizedHook invoked on HTTP 401 to refresh/invalidate tokens (may be {@code null})
     * @param priority foreground or background rate-limit priority
     * @param rateLimiter rate limiter controlling outbound pacing
     * @param apiBase base API URL
     * @param sleeper sleep callback accepting delay in seconds
     */
    public OsuApiClient(
            Supplier<String> tokenProvider, Runnable onUnauthorizedHook, Priority priority,
            RateLimiter rateLimiter, String apiBase, DoubleConsumer sleeper
    ) {
        this.tokenProvider = tokenProvider;
        this.onUnauthorizedHook = onUnauthorizedHook;
        this.priority = priority;
        this.rateLimiter = rateLimiter;
        this.apiBase = apiBase;
        this.sleeper = sleeper;
    }

    /**
     * Hook invoked when osu! responds with HTTP 401. Runs {@code onUnauthorizedHook} if present so
     * the next attempt fetches a fresh token; otherwise aborts immediately.
     *
     * @throws IllegalStateException if no unauthorized hook is configured
     */
    protected void onUnauthorized() {
        if (onUnauthorizedHook != null) {
            log.info("Received 401 from osu! API. Invalidating cached token and retrying...");
            onUnauthorizedHook.run();
            return;
        }
        throw new IllegalStateException("osu! access token is invalid or expired.");
    }

    /**
     * Sends a rate-limited {@code GET} request to {@code endpoint}, retrying HTTP 401 (with token hook),
     * HTTP 429 (honoring {@code Retry-After}), 5xx responses, and transient I/O errors up to {@link #MAX_RETRIES} times.
     *
     * @param endpoint API path beginning with {@code /} (e.g. {@code /me/osu})
     * @param params optional query parameters
     * @return parsed JSON response tree
     * @throws OsuApiNotFoundException if osu! returns HTTP 404
     * @throws OsuApiException on non-retryable HTTP errors, invalid JSON, interruption, or exhausted retries
     * @throws IllegalStateException if HTTP 401 occurs without an {@code onUnauthorizedHook}
     */
    public JsonNode get(String endpoint, Map<String, String> params) {
        String url = (params == null || params.isEmpty()) ? apiBase + endpoint : apiBase + endpoint + "?" + encodeParams(params);
        for (int attempt = 0; attempt < MAX_RETRIES; attempt++) {
            if (priority == Priority.BACKGROUND) {
                rateLimiter.acquireBackground();
            } else {
                rateLimiter.acquire();
            }
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Authorization", "Bearer " + tokenProvider.get())
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .GET().build();

            switch (executeAttempt(request, url, attempt)) {
                case AttemptOutcome.Success(String body) -> {
                    try {
                        return JsonSupport.MAPPER.readTree(body);
                    } catch (IOException e) {
                        throw new OsuApiException(HTTP_BAD_GATEWAY, "Invalid JSON returned by osu! API", e);
                    }
                }
                case AttemptOutcome.RetryImmediately ignored -> {}
                case AttemptOutcome.RetryAfterDelay(double delay, String msg) -> {
                    log.warn(msg);
                    sleeper.accept(delay);
                }
                case AttemptOutcome.Fail(RuntimeException ex) -> throw ex;
            }
        }
        throw new OsuApiException(HTTP_BAD_GATEWAY, "Failed request after " + MAX_RETRIES + " attempts: " + url);
    }

    private AttemptOutcome executeAttempt(HttpRequest request, String url, int attempt) {
        try {
            return classifyResponse(SHARED_HTTP.send(request, HttpResponse.BodyHandlers.ofString()), url, attempt);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new AttemptOutcome.Fail(new OsuApiException(HTTP_BAD_GATEWAY, "Interrupted while calling osu! API", e));
        } catch (IOException e) {
            return retryOrFail(attempt, "osu! API request error: " + e.getMessage(),
                    new OsuApiException(HTTP_BAD_GATEWAY, "Failed to communicate with osu!.", e));
        }
    }

    private AttemptOutcome classifyResponse(HttpResponse<String> response, String url, int attempt) {
        int status = response.statusCode();
        if (status == 401) {
            onUnauthorized();
            return new AttemptOutcome.RetryImmediately();
        }
        if (status == 429) {
            double delay = response.headers().firstValue("Retry-After")
                    .map(OsuApiClient::parseDoubleOrNaN).filter(Double::isFinite)
                    .orElseGet(() -> backoffDelay(attempt));
            return new AttemptOutcome.RetryAfterDelay(delay, String.format(Locale.US, "Rate limited by osu! API. Waiting %.2fs...", delay));
        }
        if (status >= 500 && status < 600) {
            return retryOrFail(attempt, "osu! API server error " + status,
                    new OsuApiException(status, "osu! API server error " + status));
        }
        if (status == 404) {
            return new AttemptOutcome.Fail(new OsuApiNotFoundException("osu! API returned 404 Not Found: " + url));
        }
        if (status < 200 || status >= 300) {
            return new AttemptOutcome.Fail(new OsuApiException(status, "osu! API error " + status + ": " + response.body()));
        }
        return new AttemptOutcome.Success(response.body());
    }

    private static AttemptOutcome retryOrFail(int attempt, String reason, RuntimeException terminal) {
        if (attempt == MAX_RETRIES - 1) {
            return new AttemptOutcome.Fail(terminal);
        }
        double delay = backoffDelay(attempt);
        return new AttemptOutcome.RetryAfterDelay(delay, String.format(Locale.US, "%s. Retrying in %.2fs...", reason, delay));
    }

    private static double backoffDelay(int attempt) {
        return Math.pow(BACKOFF_BASE, attempt) + ThreadLocalRandom.current().nextDouble(0.0, 1.0);
    }

    private static double parseDoubleOrNaN(String raw) {
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    private static void sleep(double seconds) {
        try {
            Thread.sleep((long) Math.ceil(seconds * 1000.0));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OsuApiException(HTTP_BAD_GATEWAY, "Interrupted while retrying osu! API call", e);
        }
    }

    /**
     * URL-encodes a map of query or form parameters as {@code k1=v1&k2=v2}.
     *
     * @param params key-value parameter map
     * @return {@code application/x-www-form-urlencoded} string
     */
    public static String encodeParams(Map<String, String> params) {
        StringJoiner joiner = new StringJoiner("&");
        params.forEach((k, v) -> joiner.add(encode(k) + "=" + encode(v)));
        return joiner.toString();
    }

    /**
     * UTF-8 URL-encodes a single string value.
     *
     * @param value raw text
     * @return URL-encoded string
     */
    public static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** Runtime exception signaling an HTTP or transport failure talking to osu! API v2. */
    public static class OsuApiException extends RuntimeException {
        private final int statusCode;

        /**
         * Creates an API exception with an HTTP status code and message.
         *
         * @param statusCode HTTP status code (or {@code 502} for transport/parse failures)
         * @param message failure detail
         */
        public OsuApiException(int statusCode, String message) {
            super(message);
            this.statusCode = statusCode;
        }

        /**
         * Creates an API exception wrapping an underlying cause.
         *
         * @param statusCode HTTP status code (or {@code 502} for transport/parse failures)
         * @param message failure detail
         * @param cause underlying exception
         */
        public OsuApiException(int statusCode, String message, Throwable cause) {
            super(message, cause);
            this.statusCode = statusCode;
        }

        /** @return HTTP status code associated with the upstream failure */
        public int statusCode() {
            return statusCode;
        }
    }

    /** Specialized {@link OsuApiException} raised when osu! API v2 returns HTTP 404. */
    public static final class OsuApiNotFoundException extends OsuApiException {
        /**
         * Creates a 404 exception.
         *
         * @param message failure detail
         */
        public OsuApiNotFoundException(String message) {
            super(404, message);
        }
    }
}
