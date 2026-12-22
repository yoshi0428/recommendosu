package com.recommendosu.bot;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import com.recommendosu.shared.JsonSupport;
import com.recommendosu.shared.dto.BotClassifyResponse;
import com.recommendosu.shared.dto.BotLinkDeleteResponse;
import com.recommendosu.shared.dto.BotLinkRequest;
import com.recommendosu.shared.dto.BotPlayerResponse;
import com.recommendosu.shared.dto.BotPresetDeleteResponse;
import com.recommendosu.shared.dto.BotPresetRequest;
import com.recommendosu.shared.dto.BotPresetResponse;
import com.recommendosu.shared.dto.ChangelogEntry;
import com.recommendosu.shared.dto.PlayerProfile;
import com.recommendosu.shared.dto.RecommendationPageResponse;
import com.recommendosu.shared.dto.RecommendationResponse;
import com.recommendosu.shared.dto.RecommendationSettings;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Stateless HTTP client talking to the backend's {@code /api/v1/bot/*} and {@code /api/v1/changelog} endpoints. */
public final class BackendClient {
    private static final Logger log = LoggerFactory.getLogger(BackendClient.class);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);
    private static final String HEADER_BOT_KEY = "X-Bot-Key";
    private static final String HEADER_DISCORD_USER_ID = "X-Discord-User-Id";
    private static final String HEADER_LINKED_PLAYER = "X-Linked-Player";
    private static final String LINKS_ENDPOINT = "/api/v1/bot/links/";
    private static final String PRESETS_ENDPOINT = "/api/v1/bot/presets/";
    private static final String SERVER_ERROR = "Something went wrong on the server. Try again in a bit.";
    private static final String UNREACHABLE_ERROR = "The recommender is unreachable right now. Try again in a bit.";

    private final String baseUrl;
    private final String apiKey;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    /**
     * Creates a client targeting the backend service.
     *
     * @param baseUrl backend base URL (e.g. {@code http://backend:8000}); trailing slash is stripped
     * @param apiKey shared secret sent in the {@code X-Bot-Key} header
     */
    public BackendClient(String baseUrl, String apiKey) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
    }

    /**
     * Resolves an osu! username via {@code GET /api/v1/bot/players/{username}}.
     *
     * @param username osu! username to resolve
     * @return resolved player ID and canonical username
     * @throws BackendException if the player is not found or the backend request fails
     */
    public BotPlayerResponse getPlayer(String username) {
        // Path segments require %20 rather than application/x-www-form-urlencoded '+' for spaces in osu! usernames.
        String encoded = URLEncoder.encode(username, StandardCharsets.UTF_8).replace("+", "%20");
        return parseJson(send("GET", "/api/v1/bot/players/" + encoded, null, Map.of(), false), BotPlayerResponse.class);
    }

    /**
     * Fetches the inferred difficulty, mod, and NM1-NM5 skill profile for {@code playerId}.
     */
    public PlayerProfile getPlayerProfile(long playerId) {
        return parseJson(send("GET", "/api/v1/bot/players/" + playerId + "/profile", null, Map.of(), false), PlayerProfile.class);
    }

    /**
     * Requests recommendations via {@code POST /api/v1/bot/recommend}.
     *
     * @param settings recommendation filters and target {@code playerId}
     * @param discordUserId invoking Discord user ID (used for cache isolation)
     * @param linked {@code true} when recommending for the user's own linked account (enables background play-history sync)
     * @return initial 50-row recommendation response and cache ID
     * @throws BackendException if validation fails, the player is not found, or the backend errors
     */
    public RecommendationResponse recommend(RecommendationSettings settings, long discordUserId, boolean linked) {
        Map<String, String> headers = linked
                ? Map.of(HEADER_DISCORD_USER_ID, Long.toString(discordUserId), HEADER_LINKED_PLAYER, "true")
                : Map.of(HEADER_DISCORD_USER_ID, Long.toString(discordUserId));
        return parseJson(send("POST", "/api/v1/bot/recommend", settings, headers, false), RecommendationResponse.class);
    }

    /**
     * Fetches a cached page of recommendations via {@code GET /api/v1/bot/recommend/{recId}/page}.
     *
     * @param recId cached recommendation run ID
     * @param discordUserId invoking Discord user ID
     * @param offset 0-based starting index
     * @param limit number of rows to fetch ({@code 1..100})
     * @return page slice response
     * @throws BackendException if the cache entry expired or the backend errors
     */
    public RecommendationPageResponse recommendationPage(String recId, long discordUserId, int offset, int limit) {
        String path = "/api/v1/bot/recommend/" + recId + "/page?offset=" + offset + "&limit=" + limit;
        return parseJson(send("GET", path, null, Map.of(HEADER_DISCORD_USER_ID, Long.toString(discordUserId)), false), RecommendationPageResponse.class);
    }

    /**
     * Fetches precomputed NM1-NM5 classifier probabilities via {@code GET /api/v1/bot/classify/{beatmapId}}.
     *
     * @param beatmapId numeric osu! beatmap ID
     * @return beatmap metadata and NM1-NM5 probability distribution
     * @throws BackendException if the beatmap is missing/unclassified or the backend errors
     */
    public BotClassifyResponse classify(String beatmapId) {
        return parseJson(send("GET", "/api/v1/bot/classify/" + beatmapId, null, Map.of(), false), BotClassifyResponse.class);
    }

    /**
     * Looks up a Discord user's linked osu! account via {@code GET /api/v1/bot/links/{discordUserId}}.
     *
     * @param discordUserId Discord snowflake ID
     * @return linked player, or {@link Optional#empty()} on HTTP 404
     * @throws BackendException if the backend is unreachable or returns a non-404 error
     */
    public Optional<BotPlayerResponse> getLink(long discordUserId) {
        String body = send("GET", LINKS_ENDPOINT + discordUserId, null, Map.of(), true);
        return body == null ? Optional.empty() : Optional.of(parseJson(body, BotPlayerResponse.class));
    }

    /**
     * Creates or replaces a Discord-to-osu! link via {@code PUT /api/v1/bot/links/{discordUserId}}.
     *
     * @param discordUserId Discord snowflake ID
     * @param playerId osu! numeric user ID
     * @param username canonical osu! username
     * @return stored player link
     * @throws BackendException if the backend request fails
     */
    public BotPlayerResponse setLink(long discordUserId, long playerId, String username) {
        return parseJson(send("PUT", LINKS_ENDPOINT + discordUserId,
                new BotLinkRequest(playerId, username), Map.of(), false), BotPlayerResponse.class);
    }

    /**
     * Deletes a Discord user's stored osu! link via {@code DELETE /api/v1/bot/links/{discordUserId}}.
     *
     * @param discordUserId Discord snowflake ID
     * @return {@code true} if a link existed and was removed
     * @throws BackendException if the backend request fails
     */
    public boolean deleteLink(long discordUserId) {
        BotLinkDeleteResponse resp = parseJson(send("DELETE", LINKS_ENDPOINT + discordUserId, null, Map.of(), false), BotLinkDeleteResponse.class);
        return resp != null && resp.deleted();
    }

    /**
     * Lists all saved filter presets for {@code discordUserId} via {@code GET /api/v1/bot/presets/{discordUserId}}.
     *
     * @param discordUserId Discord snowflake ID
     * @return ordered list of saved presets
     * @throws BackendException if the backend request or JSON parsing fails
     */
    public List<BotPresetResponse> listPresets(long discordUserId) {
        String body = send("GET", PRESETS_ENDPOINT + discordUserId, null, Map.of(), false);
        try {
            return JsonSupport.MAPPER.readValue(body, new TypeReference<>() {});
        } catch (JacksonException e) {
            throw new BackendException(SERVER_ERROR, e);
        }
    }

    /**
     * Looks up a single saved filter preset by name via {@code GET /api/v1/bot/presets/{discordUserId}/{name}}.
     *
     * @param discordUserId Discord snowflake ID
     * @param name preset name (matched case-insensitively)
     * @return matching preset, or {@link Optional#empty()} on HTTP 404
     * @throws BackendException if the backend is unreachable or returns a non-404 error
     */
    public Optional<BotPresetResponse> getPreset(long discordUserId, String name) {
        String encoded = encodePathSegment(name);
        String body = send("GET", PRESETS_ENDPOINT + discordUserId + "/" + encoded, null, Map.of(), true);
        return body == null ? Optional.empty() : Optional.of(parseJson(body, BotPresetResponse.class));
    }

    /**
     * Creates or updates a named filter preset via {@code PUT /api/v1/bot/presets/{discordUserId}}.
     *
     * @param discordUserId Discord snowflake ID
     * @param name preset name (1..24 characters)
     * @param settings recommendation filter settings to persist
     * @return stored preset
     * @throws BackendException if validation or the backend request fails
     */
    public BotPresetResponse savePreset(long discordUserId, String name, RecommendationSettings settings) {
        return parseJson(send("PUT", PRESETS_ENDPOINT + discordUserId,
                new BotPresetRequest(name, settings), Map.of(), false), BotPresetResponse.class);
    }

    /**
     * Deletes a saved filter preset by name via {@code DELETE /api/v1/bot/presets/{discordUserId}/{name}}.
     *
     * @param discordUserId Discord snowflake ID
     * @param name preset name to remove
     * @return {@code true} if a matching preset existed and was deleted
     * @throws BackendException if the backend request fails
     */
    public boolean deletePreset(long discordUserId, String name) {
        String encoded = encodePathSegment(name);
        BotPresetDeleteResponse resp = parseJson(
                send("DELETE", PRESETS_ENDPOINT + discordUserId + "/" + encoded, null, Map.of(), false),
                BotPresetDeleteResponse.class);
        return resp != null && resp.deleted();
    }

    private static String encodePathSegment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /**
     * Fetches release notes sorted newest-first via {@code GET /api/v1/changelog}.
     *
     * @return list of changelog entries
     * @throws BackendException if the backend request or JSON parsing fails
     */
    public List<ChangelogEntry> changelog() {
        String body = send("GET", "/api/v1/changelog", null, Map.of(), false);
        try {
            return JsonSupport.MAPPER.readValue(body, new TypeReference<>() {});
        } catch (JacksonException e) {
            throw new BackendException(SERVER_ERROR, e);
        }
    }

    private String send(String method, String path, Object jsonBody, Map<String, String> headers, boolean allow404) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(REQUEST_TIMEOUT)
                    .header(HEADER_BOT_KEY, apiKey)
                    .header("Accept", "application/json");
            headers.forEach(builder::header);
            if (jsonBody != null) {
                builder.header("Content-Type", "application/json")
                        .method(method, HttpRequest.BodyPublishers.ofString(JsonSupport.MAPPER.writeValueAsString(jsonBody)));
            } else {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            }

            HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                return response.body();
            }
            if (allow404 && status == 404) {
                return null;
            }
            // Surface backend detail text directly for expected user errors (400/404), but mask 5xx/auth details.
            if (status == 400 || status == 404) {
                throw new BackendException(extractDetail(response.body()));
            }
            if (log.isErrorEnabled()) {
                log.error("Backend request {} {} returned {}: {}", method, path, status, response.body());
            }
            throw new BackendException(SERVER_ERROR);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BackendException(UNREACHABLE_ERROR, e);
        } catch (IOException e) {
            if (log.isWarnEnabled()) {
                log.warn("Backend request {} {} failed: {}", method, path, e.getMessage());
            }
            throw new BackendException(UNREACHABLE_ERROR, e);
        }
    }

    private static <T> T parseJson(String body, Class<T> type) {
        try {
            return JsonSupport.MAPPER.readValue(body, type);
        } catch (JacksonException e) {
            throw new BackendException(SERVER_ERROR, e);
        }
    }

    private static String extractDetail(String body) {
        try {
            JsonNode node = JsonSupport.MAPPER.readTree(body);
            if (node != null && node.has("detail")) {
                return node.get("detail").asString();
            }
        } catch (JacksonException _) {
            // Non-JSON error body; fall back to raw response text below.
        }
        return body == null || body.isBlank() ? "Request failed." : body;
    }

    /** User-facing error raised when a backend API call fails or returns an error status. */
    public static final class BackendException extends RuntimeException {
        /**
         * Creates a backend exception with a Discord-safe message.
         *
         * @param message user-facing error message
         */
        public BackendException(String message) { super(message); }

        /**
         * Creates a backend exception wrapping an underlying cause.
         *
         * @param message user-facing error message
         * @param cause underlying transport or parsing failure
         */
        public BackendException(String message, Throwable cause) { super(message, cause); }
    }
}
