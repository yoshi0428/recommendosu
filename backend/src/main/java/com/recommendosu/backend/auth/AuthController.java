package com.recommendosu.backend.auth;

import com.recommendosu.backend.catalog.CatalogMetadataService;
import com.recommendosu.backend.web.ApiHttpException;
import org.springframework.beans.factory.annotation.Autowired;

import tools.jackson.databind.JsonNode;
import com.recommendosu.backend.web.OpenApiConfig;
import com.recommendosu.backend.config.RecommendOsuProperties;
import com.recommendosu.backend.web.WebMvcConfig;
import com.recommendosu.backend.osu.OsuApiClientFactory;
import com.recommendosu.shared.dto.AuthMeResponse;
import com.recommendosu.shared.dto.LogoutResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.time.Duration;

/** osu! OAuth2 login, callback, session inspection, and logout endpoints for the web client. */
@Tag(name = "Authentication", description = "osu! OAuth2 login flow and browser session management")
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {
    private final RecommendOsuProperties config;
    private final SessionTokenRepository sessionTokens;
    private final OsuOAuthService oauthService;
    private final OsuApiClientFactory apiClientFactory;
    private final CatalogMetadataService catalogMetadata;

    public AuthController(
            RecommendOsuProperties config,
            SessionTokenRepository sessionTokens,
            OsuOAuthService oauthService,
            OsuApiClientFactory apiClientFactory
    ) {
        this(config, sessionTokens, oauthService, apiClientFactory, null);
    }

    @Autowired
    public AuthController(
            RecommendOsuProperties config,
            SessionTokenRepository sessionTokens,
            OsuOAuthService oauthService,
            OsuApiClientFactory apiClientFactory,
            CatalogMetadataService catalogMetadata
    ) {
        this.config = config;
        this.sessionTokens = sessionTokens;
        this.oauthService = oauthService;
        this.apiClientFactory = apiClientFactory;
        this.catalogMetadata = catalogMetadata;
    }

    @Operation(summary = "Start osu! OAuth2 login")
    @GetMapping("/osu")
    public ResponseEntity<Void> loginWithOsu() {
        String state = oauthService.generateState();
        sessionTokens.storeState(state);
        URI target = URI.create(oauthService.buildAuthorizationUrl(state));
        return ResponseEntity.status(HttpStatus.FOUND).location(target).build();
    }

    @Operation(summary = "Handle osu! OAuth2 callback")
    @GetMapping("/osu/callback")
    public ResponseEntity<Void> osuCallback(
            @RequestParam(name = "code", required = false) String code,
            @RequestParam(name = "state", required = false) String state,
            @RequestParam(name = "error", required = false) String error
    ) {
        if (error != null && !error.isBlank()) {
            throw new ApiHttpException(HttpStatus.BAD_REQUEST, "osu! authorization failed: " + error);
        }
        if (code == null || code.isBlank()) {
            throw new ApiHttpException(HttpStatus.BAD_REQUEST, "Missing authorization code.");
        }
        if (state == null || state.isBlank()) {
            throw new ApiHttpException(HttpStatus.BAD_REQUEST, "Missing OAuth state.");
        }
        if (!sessionTokens.consumeState(state)) {
            throw new ApiHttpException(HttpStatus.BAD_REQUEST, "Invalid or expired OAuth state.");
        }

        OsuOAuthService.TokenPayload tokens = oauthService.exchangeCodeForToken(code);
        JsonNode profile = apiClientFactory.getAuthenticatedUser(tokens.accessToken());
        long playerId = profile.get("id").asLong();

        String sessionId = sessionTokens.createSession(playerId);
        sessionTokens.storeTokens(sessionId, playerId, tokens.accessToken(), tokens.refreshToken(), tokens.expiresIn());

        ResponseCookie cookie = buildSessionCookie(sessionId, SessionTokenRepository.SESSION_EXPIRATION);
        return ResponseEntity.status(HttpStatus.FOUND)
                .header(HttpHeaders.SET_COOKIE, cookie.toString())
                .location(URI.create("/"))
                .build();
    }

    @Operation(summary = "Get current player")
    @SecurityRequirement(name = OpenApiConfig.SECURITY_SESSION_COOKIE)
    @GetMapping("/me")
    public AuthMeResponse currentPlayer(@CurrentPlayer long playerId) {
        return new AuthMeResponse(playerId, catalogMetadata != null ? catalogMetadata.statusSyncedAt() : null);
    }

    @Operation(summary = "Log out")
    @PostMapping("/logout")
    public ResponseEntity<LogoutResponse> logout(
            @Parameter(hidden = true) @CookieValue(name = WebMvcConfig.SESSION_COOKIE_NAME, required = false) String sessionId
    ) {
        if (sessionId != null && !sessionId.isBlank()) {
            sessionTokens.deleteSession(sessionId);
        }
        ResponseCookie expired = buildSessionCookie("", Duration.ZERO);
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, expired.toString())
                .body(new LogoutResponse("Logged out successfully."));
    }

    private ResponseCookie buildSessionCookie(String value, Duration maxAge) {
        return ResponseCookie.from(WebMvcConfig.SESSION_COOKIE_NAME, value)
                .path("/")
                .httpOnly(true)
                .sameSite("Lax")
                .secure(config.sessionCookieSecure())
                .maxAge(maxAge)
                .build();
    }
}
