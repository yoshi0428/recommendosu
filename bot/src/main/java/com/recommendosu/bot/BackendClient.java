package com.recommendosu.bot;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.JsonNode;
import com.recommendosu.shared.JsonSupport;
import com.recommendosu.shared.dto.BotClassifyResponse;
import com.recommendosu.shared.dto.BotLinkRequest;
import com.recommendosu.shared.dto.BotPlayerResponse;
import com.recommendosu.shared.dto.ChangelogEntry;
import com.recommendosu.shared.dto.DeleteResponse;
import com.recommendosu.shared.dto.PlayerProfile;
import com.recommendosu.shared.dto.PresetRequest;
import com.recommendosu.shared.dto.PresetResponse;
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

    public BackendClient(String baseUrl, String apiKey) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
    }

    public BotPlayerResponse getPlayer(String username) {
        return get("/api/v1/bot/players/" + encodePathSegment(username), BotPlayerResponse.class);
    }

    public PlayerProfile getPlayerProfile(long playerId) {
        return get("/api/v1/bot/players/" + playerId + "/profile", PlayerProfile.class);
    }

    public RecommendationResponse recommend(RecommendationSettings settings, long discordUserId, boolean linked) {
        Map<String, String> headers = linked
                ? Map.of(HEADER_DISCORD_USER_ID, Long.toString(discordUserId), HEADER_LINKED_PLAYER, "true")
                : Map.of(HEADER_DISCORD_USER_ID, Long.toString(discordUserId));
        return post("/api/v1/bot/recommend", settings, headers, RecommendationResponse.class);
    }

    public RecommendationPageResponse recommendationPage(String recId, long discordUserId, int offset, int limit) {
        String path = "/api/v1/bot/recommend/" + recId + "/page?offset=" + offset + "&limit=" + limit;
        return get(path, Map.of(HEADER_DISCORD_USER_ID, Long.toString(discordUserId)), RecommendationPageResponse.class);
    }

    public BotClassifyResponse classify(String beatmapId) {
        return get("/api/v1/bot/classify/" + beatmapId, BotClassifyResponse.class);
    }

    public Optional<BotPlayerResponse> getLink(long discordUserId) {
        return getOptional(LINKS_ENDPOINT + discordUserId, BotPlayerResponse.class);
    }

    public BotPlayerResponse setLink(long discordUserId, long playerId, String username) {
        return put(LINKS_ENDPOINT + discordUserId, new BotLinkRequest(playerId, username), BotPlayerResponse.class);
    }

    public boolean deleteLink(long discordUserId) {
        return delete(LINKS_ENDPOINT + discordUserId);
    }

    public List<PresetResponse> listPresets(long discordUserId) {
        return get(PRESETS_ENDPOINT + discordUserId, new TypeReference<>() {});
    }

    public Optional<PresetResponse> getPreset(long discordUserId, String name) {
        return getOptional(PRESETS_ENDPOINT + discordUserId + "/" + encodePathSegment(name), PresetResponse.class);
    }

    public PresetResponse savePreset(long discordUserId, String name, RecommendationSettings settings) {
        return put(PRESETS_ENDPOINT + discordUserId, new PresetRequest(name, settings), PresetResponse.class);
    }

    public boolean deletePreset(long discordUserId, String name) {
        return delete(PRESETS_ENDPOINT + discordUserId + "/" + encodePathSegment(name));
    }

    public List<ChangelogEntry> changelog() {
        return get("/api/v1/changelog", new TypeReference<>() {});
    }

    private <T> T get(String path, Class<T> type) {
        return get(path, Map.of(), type);
    }

    private <T> T get(String path, Map<String, String> headers, Class<T> type) {
        return parseJson(send("GET", path, null, headers, false), JsonSupport.MAPPER.constructType(type));
    }

    private <T> T get(String path, TypeReference<T> type) {
        return parseJson(send("GET", path, null, Map.of(), false), JsonSupport.MAPPER.constructType(type));
    }

    private <T> Optional<T> getOptional(String path, Class<T> type) {
        String body = send("GET", path, null, Map.of(), true);
        return body == null ? Optional.empty() : Optional.of(parseJson(body, JsonSupport.MAPPER.constructType(type)));
    }

    private <T> T post(String path, Object jsonBody, Map<String, String> headers, Class<T> type) {
        return parseJson(send("POST", path, jsonBody, headers, false), JsonSupport.MAPPER.constructType(type));
    }

    private <T> T put(String path, Object jsonBody, Class<T> type) {
        return parseJson(send("PUT", path, jsonBody, Map.of(), false), JsonSupport.MAPPER.constructType(type));
    }

    private boolean delete(String path) {
        DeleteResponse resp = parseJson(
                send("DELETE", path, null, Map.of(), false),
                JsonSupport.MAPPER.constructType(DeleteResponse.class));
        return resp != null && resp.deleted();
    }

    private static String encodePathSegment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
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

    private static <T> T parseJson(String body, JavaType type) {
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
        public BackendException(String message) { super(message); }
        public BackendException(String message, Throwable cause) { super(message, cause); }
    }
}
