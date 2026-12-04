package com.recommendosu.bot;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.recommendosu.shared.JsonSupport;
import com.recommendosu.shared.dto.BotClassifyResponse;
import com.recommendosu.shared.dto.BotLinkDeleteResponse;
import com.recommendosu.shared.dto.BotLinkRequest;
import com.recommendosu.shared.dto.BotPlayerResponse;
import com.recommendosu.shared.dto.ChangelogEntry;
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
    private static final String SERVER_ERROR = "Something went wrong on the server. Try again in a bit.";
    private static final String UNREACHABLE_ERROR = "The recommender is unreachable right now. Try again in a bit.";

    private final String baseUrl, apiKey;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public BackendClient(String baseUrl, String apiKey) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
    }

    public BotPlayerResponse getPlayer(String username) {
        String encoded = URLEncoder.encode(username, StandardCharsets.UTF_8).replace("+", "%20");
        return parseJson(send("GET", "/api/v1/bot/players/" + encoded, null, Map.of(), false), BotPlayerResponse.class);
    }

    public RecommendationResponse recommend(RecommendationSettings settings, long discordUserId, boolean linked) {
        Map<String, String> headers = linked
                ? Map.of(HEADER_DISCORD_USER_ID, Long.toString(discordUserId), HEADER_LINKED_PLAYER, "true")
                : Map.of(HEADER_DISCORD_USER_ID, Long.toString(discordUserId));
        return parseJson(send("POST", "/api/v1/bot/recommend", settings, headers, false), RecommendationResponse.class);
    }

    public RecommendationPageResponse recommendationPage(String recId, long discordUserId, int offset, int limit) {
        String path = "/api/v1/bot/recommend/" + recId + "/page?offset=" + offset + "&limit=" + limit;
        return parseJson(send("GET", path, null, Map.of(HEADER_DISCORD_USER_ID, Long.toString(discordUserId)), false),
                RecommendationPageResponse.class);
    }

    public BotClassifyResponse classify(String beatmapId) {
        return parseJson(send("GET", "/api/v1/bot/classify/" + beatmapId, null, Map.of(), false), BotClassifyResponse.class);
    }

    public Optional<BotPlayerResponse> getLink(long discordUserId) {
        String body = send("GET", "/api/v1/bot/links/" + discordUserId, null, Map.of(), true);
        return body == null ? Optional.empty() : Optional.of(parseJson(body, BotPlayerResponse.class));
    }

    public BotPlayerResponse setLink(long discordUserId, long playerId, String username) {
        return parseJson(send("PUT", "/api/v1/bot/links/" + discordUserId,
                new BotLinkRequest(playerId, username), Map.of(), false), BotPlayerResponse.class);
    }

    public boolean deleteLink(long discordUserId) {
        BotLinkDeleteResponse resp = parseJson(
                send("DELETE", "/api/v1/bot/links/" + discordUserId, null, Map.of(), false), BotLinkDeleteResponse.class);
        return resp != null && resp.deleted();
    }

    public List<ChangelogEntry> changelog() {
        String body = send("GET", "/api/v1/changelog", null, Map.of(), false);
        try {
            return JsonSupport.MAPPER.readValue(body, new TypeReference<>() {});
        } catch (IOException e) {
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
            if (status == 400 || status == 404) {
                throw new BackendException(extractDetail(response.body()));
            }
            log.error("Backend request {} {} returned {}: {}", method, path, status, response.body());
            throw new BackendException(SERVER_ERROR);
        } catch (BackendException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BackendException(UNREACHABLE_ERROR, e);
        } catch (IOException e) {
            log.warn("Backend request {} {} failed: {}", method, path, e.getMessage());
            throw new BackendException(UNREACHABLE_ERROR, e);
        }
    }

    private static <T> T parseJson(String body, Class<T> type) {
        try {
            return JsonSupport.MAPPER.readValue(body, type);
        } catch (IOException e) {
            throw new BackendException(SERVER_ERROR, e);
        }
    }

    private static String extractDetail(String body) {
        try {
            JsonNode node = JsonSupport.MAPPER.readTree(body);
            if (node != null && node.has("detail")) {
                return node.get("detail").asText();
            }
        } catch (JsonProcessingException ignored) {}
        return body == null || body.isBlank() ? "Request failed." : body;
    }

    public static final class BackendException extends RuntimeException {
        public BackendException(String message) { super(message); }
        public BackendException(String message, Throwable cause) { super(message, cause); }
    }
}
