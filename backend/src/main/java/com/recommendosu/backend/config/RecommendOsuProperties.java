package com.recommendosu.backend.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.nio.file.Path;

/** Immutable Spring Boot configuration properties bound from {@code application.yml} and env vars. */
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

    public Path dbFile() { return Path.of(dbPath); }
    public Path appDbFile() { return Path.of(appDbPath); }
    public Path changelogFile() { return Path.of(changelogPath); }
    public boolean hasOAuthCredentials() { return osuClientId != null && osuClientSecret != null && osuRedirectUri != null; }
    public boolean hasClientCredentials() { return osuClientId != null && osuClientSecret != null; }
    public boolean isPlayedMapsSyncEnabled() { return isEnabled(playedMapsSync); }
    public boolean isFeedbackCheckEnabled() { return isEnabled(feedbackCheck); }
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
