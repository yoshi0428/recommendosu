package com.recommendosu.backend.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.recommendosu.backend.auth.OsuOAuthService;
import com.recommendosu.backend.config.RecommendOsuProperties;
import com.recommendosu.backend.config.WebMvcConfig;
import com.recommendosu.backend.osu.OsuApiClientFactory;
import com.recommendosu.backend.store.SessionTokenRepository;
import com.recommendosu.shared.dto.AuthMeResponse;
import com.recommendosu.shared.dto.LogoutResponse;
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

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {
    private final RecommendOsuProperties config;
    private final SessionTokenRepository sessionTokens;
    private final OsuOAuthService oauthService;
    private final OsuApiClientFactory apiClientFactory;

    public AuthController(
            RecommendOsuProperties config,
            SessionTokenRepository sessionTokens,
            OsuOAuthService oauthService,
            OsuApiClientFactory apiClientFactory
    ) {
        this.config = config;
        this.sessionTokens = sessionTokens;
        this.oauthService = oauthService;
        this.apiClientFactory = apiClientFactory;
    }

    @GetMapping("/osu")
    public ResponseEntity<Void> loginWithOsu() {
        String state = oauthService.generateState();
        sessionTokens.storeState(state);
        URI target = URI.create(oauthService.buildAuthorizationUrl(state));
        return ResponseEntity.status(HttpStatus.FOUND).location(target).build();
    }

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

    @GetMapping("/me")
    public AuthMeResponse currentPlayer(@CurrentPlayer long playerId) {
        return new AuthMeResponse(playerId);
    }

    @PostMapping("/logout")
    public ResponseEntity<LogoutResponse> logout(
            @CookieValue(name = WebMvcConfig.SESSION_COOKIE_NAME, required = false) String sessionId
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
