package com.recommendosu.backend.osu;

import com.fasterxml.jackson.databind.JsonNode;
import com.recommendosu.backend.auth.OsuOAuthService;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * Injectable factory for {@link OsuApiClient} instances so controllers, services, and background
 * workers share {@link OsuOAuthService}'s single cached application token and remain mockable in tests.
 */
@Service
public class OsuApiClientFactory {
    private final OsuApiClient appClient;
    private final OsuApiClient backgroundClient;

    /**
     * Creates the shared foreground and background application-token clients.
     *
     * @param oauthService service managing the cached client-credentials token
     */
    public OsuApiClientFactory(OsuOAuthService oauthService) {
        this.appClient = new OsuApiClient(
                oauthService::getApplicationAccessToken,
                oauthService::invalidateApplicationAccessToken,
                OsuApiClient.Priority.FOREGROUND
        );
        this.backgroundClient = new OsuApiClient(
                oauthService::getApplicationAccessToken,
                oauthService::invalidateApplicationAccessToken,
                OsuApiClient.Priority.BACKGROUND
        );
    }

    /**
     * Creates a foreground client authenticated with a user's personal OAuth access token.
     *
     * @param accessToken user bearer token
     * @return foreground {@link OsuApiClient}
     */
    public OsuApiClient forUserToken(String accessToken) {
        return new OsuApiClient(accessToken);
    }

    /**
     * Returns the shared foreground client backed by the application's client-credentials token.
     *
     * @return foreground application {@link OsuApiClient}
     */
    public OsuApiClient forApplication() {
        return appClient;
    }

    /**
     * Returns the shared low-priority client for background workers (yields to foreground traffic).
     *
     * @return background application {@link OsuApiClient}
     */
    public OsuApiClient forBackground() {
        return backgroundClient;
    }

    /**
     * Fetches the authenticated user's osu!standard profile via {@code GET /me/osu}.
     *
     * @param accessToken user OAuth bearer token
     * @return JSON user profile object containing {@code id} and {@code username}
     * @throws OsuApiClient.OsuApiException if osu! rejects or fails the request
     */
    public JsonNode getAuthenticatedUser(String accessToken) {
        return forUserToken(accessToken).get("/me/osu", Map.of());
    }
}
