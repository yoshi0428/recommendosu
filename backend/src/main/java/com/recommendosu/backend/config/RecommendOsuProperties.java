package com.recommendosu.backend.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.nio.file.Path;

/**
 * Immutable Spring Boot configuration properties bound from {@code application.yml} and environment variables
 * under the {@code recommendosu.*} prefix.
 *
 * @param dbPath path to the read-only catalog database ({@code recommender.db})
 * @param appDbPath path to the mutable runtime database ({@code app.db})
 * @param changelogPath path to {@code changelog.json}
 * @param osuClientId osu! OAuth2 client ID (normalized to {@code null} when blank)
 * @param osuClientSecret osu! OAuth2 client secret (normalized to {@code null} when blank)
 * @param osuRedirectUri osu! OAuth2 callback URL (normalized to {@code null} when blank)
 * @param sessionCookieSecure whether the {@code session_id} cookie sets the {@code Secure} attribute
 * @param botApiKey shared secret required in {@code X-Bot-Key} for {@code /api/v1/bot/**}
 * @param playedMapsSync toggle for the background played-maps sync worker ({@code "0"}/{@code "false"} disables)
 * @param feedbackCheck toggle for hourly feedback play-verification checks ({@code "0"}/{@code "false"} disables)
 * @param variantTableCache toggle for the memory-mapped {@code .jcache} sidecar ({@code "0"}/{@code "false"} disables)
 * @param updateScoresOnline whether recommendation requests refresh player scores from osu! API v2
 */
@ConfigurationProperties(prefix = "recommendosu")
public record RecommendOsuProperties(
        @DefaultValue("catalog/recommender.db") String dbPath,
        @DefaultValue("catalog/app.db") String appDbPath,
        @DefaultValue("catalog/changelog.json") String changelogPath,
        @DefaultValue("") String osuClientId,
        @DefaultValue("") String osuClientSecret,
        @DefaultValue("") String osuRedirectUri,
        @DefaultValue("false") boolean sessionCookieSecure,
        @DefaultValue("") String botApiKey,
        @DefaultValue("true") String playedMapsSync,
        @DefaultValue("true") String feedbackCheck,
        @DefaultValue("true") String variantTableCache,
        @DefaultValue("true") boolean updateScoresOnline
) {
    public RecommendOsuProperties {
        osuClientId = blankToNull(osuClientId);
        osuClientSecret = blankToNull(osuClientSecret);
        osuRedirectUri = blankToNull(osuRedirectUri);
        botApiKey = blankToNull(botApiKey);
    }

    /** @return resolved {@link Path} to the read-only catalog database */
    public Path dbFile() { return Path.of(dbPath); }

    /** @return resolved {@link Path} to the mutable runtime database */
    public Path appDbFile() { return Path.of(appDbPath); }

    /** @return resolved {@link Path} to {@code changelog.json} */
    public Path changelogFile() { return Path.of(changelogPath); }

    /** @return {@code true} if client ID, secret, and redirect URI are all configured for browser OAuth login */
    public boolean hasOAuthCredentials() { return osuClientId != null && osuClientSecret != null && osuRedirectUri != null; }

    /** @return {@code true} if client ID and secret are configured for application-level osu! API access */
    public boolean hasClientCredentials() { return osuClientId != null && osuClientSecret != null; }

    /** @return {@code true} when background played-maps syncing is enabled */
    public boolean isPlayedMapsSyncEnabled() { return isEnabled(playedMapsSync); }

    /** @return {@code true} when scheduled feedback play verification is enabled */
    public boolean isFeedbackCheckEnabled() { return isEnabled(feedbackCheck); }

    /** @return {@code true} when reading/writing the binary {@code .jcache} sidecar is enabled */
    public boolean isVariantTableCacheEnabled() { return isEnabled(variantTableCache); }

    // Feature toggles bound as String so deployment env vars can pass "0", "false", or blank.
    private static boolean isEnabled(String raw) {
        if (raw == null || raw.isBlank()) {
            return true;
        }
        String trimmed = raw.trim();
        return !"0".equals(trimmed) && !"false".equalsIgnoreCase(trimmed);
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s;
    }
}
