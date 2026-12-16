package com.recommendosu.backend.auth;

import tools.jackson.databind.JsonNode;
import com.recommendosu.backend.config.RecommendOsuProperties;
import com.recommendosu.backend.osu.OsuApiClient;
import com.recommendosu.backend.repository.SessionTokenRepository;
import com.recommendosu.backend.repository.SqliteStore;
import com.recommendosu.shared.JsonSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** osu! OAuth2 authorization, token refresh (with concurrent rotation), and shared cached app token. */
@Service
public class OsuOAuthService {
    private static final Logger log = LoggerFactory.getLogger(OsuOAuthService.class);

    public static final String OSU_AUTHORIZE_URL = "https://osu.ppy.sh/oauth/authorize";
    public static final String OSU_TOKEN_URL = "https://osu.ppy.sh/oauth/token";
    public static final String OSU_SCOPES = "public identify";
    /** Safety margin subtracted from token expiry so tokens refresh before osu! rejects them mid-request. */
    public static final Duration TOKEN_EXPIRY_BUFFER = Duration.ofSeconds(60);

    private static final int STATE_TOKEN_BYTES = 32;
    private static final long DEFAULT_TOKEN_TTL_SECONDS = 3600L;
    private static final Duration TOKEN_REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final int HTTP_BAD_GATEWAY = 502;
    private static final String PARAM_GRANT_TYPE = "grant_type";
    private static final String PARAM_REFRESH_TOKEN = "refresh_token";

    private record CachedAppToken(String token, Instant expiresAt) {
        boolean isValidAt(Instant now) {
            return now.isBefore(expiresAt);
        }
    }

    /**
     * Parsed OAuth2 token response returned by osu!'s {@code /oauth/token} endpoint.
     *
     * @param accessToken bearer access token
     * @param refreshToken refresh token (or empty string for client-credentials grants)
     * @param expiresIn token lifetime reported by osu!
     */
    public record TokenPayload(String accessToken, String refreshToken, Duration expiresIn) {}

    private final RecommendOsuProperties config;
    private final SessionTokenRepository sessionTokens;
    private final String tokenUrl;
    private CachedAppToken cachedAppToken;

    /**
     * Creates the OAuth service targeting the production osu! token endpoint.
     *
     * @param config application properties containing osu! OAuth credentials
     * @param sessionTokens repository persisting per-session user tokens
     */
    @Autowired
    public OsuOAuthService(RecommendOsuProperties config, SessionTokenRepository sessionTokens) {
        this(config, sessionTokens, OSU_TOKEN_URL);
    }

    /**
     * Creates the OAuth service with a custom token endpoint URL (used by tests).
     *
     * @param config application properties containing osu! OAuth credentials
     * @param sessionTokens repository persisting per-session user tokens
     * @param tokenUrl OAuth2 token endpoint URL
     */
    public OsuOAuthService(RecommendOsuProperties config, SessionTokenRepository sessionTokens, String tokenUrl) {
        this.config = config;
        this.sessionTokens = sessionTokens;
        this.tokenUrl = tokenUrl;
    }

    /**
     * Generates a cryptographically random URL-safe OAuth CSRF state token.
     *
     * @return random base64url state string
     */
    public String generateState() {
        return SqliteStore.randomUrlSafeToken(STATE_TOKEN_BYTES);
    }

    /**
     * Constructs the osu! OAuth2 authorization redirect URL for the given CSRF state.
     *
     * @param state CSRF state previously persisted via {@link SessionTokenRepository#storeState(String)}
     * @return fully encoded osu! authorization URL
     * @throws IllegalStateException if OAuth client credentials or redirect URI are missing
     */
    public String buildAuthorizationUrl(String state) {
        requireOAuthConfig();
        Map<String, String> params = new LinkedHashMap<>();
        params.put("client_id", config.osuClientId());
        params.put("redirect_uri", config.osuRedirectUri());
        params.put("response_type", "code");
        params.put("scope", OSU_SCOPES);
        params.put("state", state);
        return OSU_AUTHORIZE_URL + "?" + OsuApiClient.encodeParams(params);
    }

    /**
     * Exchanges an authorization code from the OAuth callback for user access and refresh tokens.
     *
     * @param code authorization code returned by osu!
     * @return parsed token payload
     * @throws IllegalStateException if OAuth configuration is incomplete
     * @throws OsuApiClient.OsuApiException if the token exchange request fails
     */
    public TokenPayload exchangeCodeForToken(String code) {
        requireOAuthConfig();
        return parseTokenPayload(requestToken(Map.of(
                "code", code, PARAM_GRANT_TYPE, "authorization_code", "redirect_uri", config.osuRedirectUri())), "");
    }

    /**
     * Refreshes an expired user access token using its stored refresh token.
     *
     * @param refreshToken osu! OAuth refresh token
     * @return refreshed token payload (retaining {@code refreshToken} if osu! omits a rotated token)
     * @throws IllegalStateException if OAuth configuration is incomplete
     * @throws OsuApiClient.OsuApiException if osu! rejects or fails the refresh request
     */
    public TokenPayload refreshAccessToken(String refreshToken) {
        requireOAuthConfig();
        return parseTokenPayload(requestToken(Map.of(PARAM_REFRESH_TOKEN, refreshToken, PARAM_GRANT_TYPE, PARAM_REFRESH_TOKEN)), refreshToken);
    }

    /**
     * Returns a valid osu! access token for {@code sessionId}, transparently refreshing and persisting
     * rotated tokens when within {@link #TOKEN_EXPIRY_BUFFER} of expiry.
     *
     * @param sessionId active browser session token
     * @return valid osu! bearer access token
     * @throws IllegalArgumentException if no tokens exist for {@code sessionId}
     * @throws OsuAuthorizationRevokedException if osu! rejects the refresh token (after ending the session)
     * @throws OsuApiClient.OsuApiException if refreshing fails due to a transient upstream error
     */
    public String getAccessToken(String sessionId) {
        SessionTokenRepository.OAuthTokens tokens = sessionTokens.getTokens(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("No OAuth tokens found for this session."));
        if (tokens.expiresAt().isAfter(Instant.now().plus(TOKEN_EXPIRY_BUFFER))) {
            return tokens.accessToken();
        }
        TokenPayload refreshed;
        try {
            refreshed = refreshAccessToken(tokens.refreshToken());
        } catch (OsuApiClient.OsuApiException exc) {
            if (exc.statusCode() != 400 && exc.statusCode() != 401) {
                throw exc;
            }
            // Another concurrent request for this session may have already rotated the token.
            Optional<SessionTokenRepository.OAuthTokens> current = sessionTokens.getTokens(sessionId);
            if (current.isPresent() && !current.get().refreshToken().equals(tokens.refreshToken())) {
                return current.get().accessToken();
            }
            log.info("osu! rejected the refresh token of a session. Ending the session.");
            sessionTokens.deleteSession(sessionId);
            throw new OsuAuthorizationRevokedException("Your osu! authorization expired or was revoked. Please log in again.", exc);
        }
        sessionTokens.updateTokens(sessionId, refreshed.accessToken(), refreshed.refreshToken(), refreshed.expiresIn());
        return refreshed.accessToken();
    }

    /**
     * Returns a cached osu! client-credentials token ({@code scope=public}), fetching a new one when absent or expired.
     *
     * @return valid application bearer access token
     * @throws IllegalStateException if {@code OSU_CLIENT_ID} or {@code OSU_CLIENT_SECRET} is missing
     * @throws OsuApiClient.OsuApiException if osu! rejects the client-credentials request
     */
    public synchronized String getApplicationAccessToken() {
        Instant now = Instant.now();
        if (cachedAppToken == null || !cachedAppToken.isValidAt(now)) {
            if (!config.hasClientCredentials()) {
                throw new IllegalStateException("Missing OSU_CLIENT_ID or OSU_CLIENT_SECRET");
            }
            TokenPayload payload = parseTokenPayload(requestToken(Map.of(PARAM_GRANT_TYPE, "client_credentials", "scope", "public")), "");
            cachedAppToken = new CachedAppToken(payload.accessToken(), now.plus(payload.expiresIn()).minus(TOKEN_EXPIRY_BUFFER));
            log.info("Authenticated with osu! API (client credentials).");
        }
        return cachedAppToken.token();
    }

    /** Clears the cached client-credentials token so the next request fetches a fresh one (e.g. after HTTP 401). */
    public synchronized void invalidateApplicationAccessToken() {
        cachedAppToken = null;
    }

    private JsonNode requestToken(Map<String, String> grant) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("client_id", config.osuClientId());
        form.put("client_secret", config.osuClientSecret());
        form.putAll(grant);

        HttpRequest request = HttpRequest.newBuilder(URI.create(tokenUrl))
                .timeout(TOKEN_REQUEST_TIMEOUT)
                .header("Accept", "application/json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(OsuApiClient.encodeParams(form)))
                .build();
        try {
            HttpResponse<String> response = OsuApiClient.SHARED_HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                if (log.isErrorEnabled()) {
                    log.error("Token request failed ({}): {}", response.statusCode(), response.body());
                }
                throw new OsuApiClient.OsuApiException(response.statusCode(), "Failed to communicate with osu!.");
            }
            return JsonSupport.MAPPER.readTree(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OsuApiClient.OsuApiException(HTTP_BAD_GATEWAY, "Interrupted while requesting osu! token", e);
        } catch (IOException e) {
            throw new OsuApiClient.OsuApiException(HTTP_BAD_GATEWAY, "Failed to communicate with osu!.", e);
        }
    }

    private static TokenPayload parseTokenPayload(JsonNode json, String fallbackRefresh) {
        if (json == null || !json.hasNonNull("access_token")) {
            throw new OsuApiClient.OsuApiException(HTTP_BAD_GATEWAY, "osu! token response missing access_token");
        }
        String refresh = json.hasNonNull(PARAM_REFRESH_TOKEN) ? json.get(PARAM_REFRESH_TOKEN).asString() : fallbackRefresh;
        long expiresIn = json.hasNonNull("expires_in") ? json.get("expires_in").asLong() : DEFAULT_TOKEN_TTL_SECONDS;
        return new TokenPayload(json.get("access_token").asString(), refresh, Duration.ofSeconds(expiresIn));
    }

    private void requireOAuthConfig() {
        if (!config.hasOAuthCredentials()) {
            throw new IllegalStateException("Missing OSU_CLIENT_ID, OSU_CLIENT_SECRET, or OSU_REDIRECT_URI");
        }
    }

    /** Raised when osu! rejects a session's refresh token (revoked or expired authorization). */
    public static final class OsuAuthorizationRevokedException extends RuntimeException {
        /**
         * Creates a revoked-authorization exception.
         *
         * @param message user-facing explanation prompting re-login
         * @param cause underlying upstream token failure
         */
        public OsuAuthorizationRevokedException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
