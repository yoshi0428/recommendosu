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

    public OsuApiClient forUserToken(String accessToken) {
        return new OsuApiClient(accessToken);
    }

    public OsuApiClient forApplication() {
        return appClient;
    }

    public OsuApiClient forBackground() {
        return backgroundClient;
    }

    public JsonNode getAuthenticatedUser(String accessToken) {
        return forUserToken(accessToken).get("/me/osu", Map.of());
    }
}
