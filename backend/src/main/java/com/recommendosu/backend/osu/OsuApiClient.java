package com.recommendosu.backend.osu;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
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
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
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

    public OsuApiClient(String accessToken) {
        this(() -> accessToken, null, Priority.FOREGROUND, RateLimiter.SHARED, API_BASE, OsuApiClient::sleep);
    }

    public OsuApiClient(Supplier<String> tokenProvider, Runnable onUnauthorizedHook, Priority priority) {
        this(tokenProvider, onUnauthorizedHook, priority, RateLimiter.SHARED, API_BASE, OsuApiClient::sleep);
    }

    public OsuApiClient(String accessToken, boolean lowPriority, RateLimiter rateLimiter, String apiBase, DoubleConsumer sleeper) {
        this(() -> accessToken, null, lowPriority ? Priority.BACKGROUND : Priority.FOREGROUND, rateLimiter, apiBase, sleeper);
    }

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

    private void onUnauthorized() {
        if (onUnauthorizedHook != null) {
            log.info("Received 401 from osu! API. Invalidating cached token and retrying...");
            onUnauthorizedHook.run();
            return;
        }
        throw new IllegalStateException("osu! access token is invalid or expired.");
    }

    /** Sends a rate-limited GET request, retrying 401/429/5xx and transient I/O errors up to {@link #MAX_RETRIES} times. */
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
                    } catch (JacksonException e) {
                        throw new OsuApiException(HTTP_BAD_GATEWAY, "Invalid JSON returned by osu! API", e);
                    }
                }
                case AttemptOutcome.RetryImmediately _ -> {
                    // Token was invalidated in classifyResponse; continue directly to the next attempt.
                }
                case AttemptOutcome.RetryAfterDelay(double delay, String msg) -> {
                    log.warn(msg);
                    sleeper.accept(delay);
                }
                case AttemptOutcome.Fail(RuntimeException ex) -> throw ex;
            }
        }
        throw new OsuApiException(HTTP_BAD_GATEWAY, "Failed request after " + MAX_RETRIES + " attempts: " + url);
    }

    /** Paginates an offset-based osu! API v2 JSON-array endpoint until {@code maxItems} or a short page. */
    public void getPaginated(
            String endpoint, Map<String, String> baseParams, int pageSize, int maxItems, Consumer<JsonNode> pageConsumer
    ) {
        if (pageSize <= 0 || maxItems <= 0) {
            return;
        }
        int count = 0;
        while (count < maxItems) {
            int reqLimit = Math.min(pageSize, maxItems - count);
            Map<String, String> params = new LinkedHashMap<>();
            if (baseParams != null) {
                params.putAll(baseParams);
            }
            params.put("limit", String.valueOf(reqLimit));
            params.put("offset", String.valueOf(count));
            JsonNode page = get(endpoint, params);
            if (page == null || !page.isArray()) {
                return;
            }
            pageConsumer.accept(page);
            int received = page.size();
            count += received;
            if (received < reqLimit) {
                return;
            }
        }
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
        } catch (NumberFormatException _) {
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

    public static String encodeParams(Map<String, String> params) {
        StringJoiner joiner = new StringJoiner("&");
        params.forEach((k, v) -> joiner.add(encode(k) + "=" + encode(v)));
        return joiner.toString();
    }

    public static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** Runtime exception signaling an HTTP or transport failure talking to osu! API v2. */
    public static class OsuApiException extends RuntimeException {
        private final int statusCode;

        public OsuApiException(int statusCode, String message) {
            super(message);
            this.statusCode = statusCode;
        }

        public OsuApiException(int statusCode, String message, Throwable cause) {
            super(message, cause);
            this.statusCode = statusCode;
        }

        public int statusCode() {
            return statusCode;
        }
    }

    /** Specialized {@link OsuApiException} raised when osu! API v2 returns HTTP 404. */
    public static final class OsuApiNotFoundException extends OsuApiException {
        public OsuApiNotFoundException(String message) {
            super(404, message);
        }
    }
}
