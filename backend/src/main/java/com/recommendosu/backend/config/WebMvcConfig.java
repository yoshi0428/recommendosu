package com.recommendosu.backend.config;

import com.recommendosu.backend.repository.SessionTokenRepository;
import com.recommendosu.backend.controller.ApiHttpException;
import com.recommendosu.backend.controller.AuthenticatedPlayer;
import com.recommendosu.backend.controller.CurrentPlayer;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
import org.jspecify.annotations.NonNull;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.util.WebUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/** Registers the {@code /api/v1/bot/**} key interceptor and the {@link CurrentPlayer} session resolver. */
@Configuration
public class WebMvcConfig implements WebMvcConfigurer {
    /** HTTP header carrying the shared secret for Discord bot endpoints. */
    public static final String BOT_KEY_HEADER = "X-Bot-Key";
    /** HTTP-only browser cookie storing the active session token. */
    public static final String SESSION_COOKIE_NAME = "session_id";

    private final RecommendOsuProperties config;
    private final SessionTokenRepository sessionTokens;

    /**
     * Creates the Spring MVC configuration.
     *
     * @param config application properties containing the expected bot API key
     * @param sessionTokens repository used to validate {@code session_id} cookies
     */
    public WebMvcConfig(RecommendOsuProperties config, SessionTokenRepository sessionTokens) {
        this.config = config;
        this.sessionTokens = sessionTokens;
    }

    /**
     * Registers constant-time {@code X-Bot-Key} verification on {@code /api/v1/bot/**}.
     *
     * @param registry Spring MVC interceptor registry
     */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new BotApiKeyInterceptor(config)).addPathPatterns("/api/v1/bot/**");
    }

    /**
     * Registers the {@link CurrentPlayer} parameter resolver for authenticated controller methods.
     *
     * @param resolvers Spring MVC argument resolver list
     */
    @Override
    public void addArgumentResolvers(@NonNull List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(new CurrentPlayerArgumentResolver(sessionTokens));
    }

    private record BotApiKeyInterceptor(RecommendOsuProperties config) implements HandlerInterceptor {
        @Override
        public boolean preHandle(@NonNull HttpServletRequest req, @NonNull HttpServletResponse res, @NonNull Object handler) {
            String expected = config.botApiKey();
            String botKey = req.getHeader(BOT_KEY_HEADER);
            // Constant-time comparison avoids timing side-channels against the shared bot secret.
            if (expected == null || expected.isEmpty() || botKey == null
                    || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), botKey.getBytes(StandardCharsets.UTF_8))) {
                throw new ApiHttpException(HttpStatus.UNAUTHORIZED, "Invalid bot API key.");
            }
            return true;
        }
    }

    private record CurrentPlayerArgumentResolver(SessionTokenRepository sessionTokens) implements HandlerMethodArgumentResolver {
        @Override
        public boolean supportsParameter(@NonNull MethodParameter param) {
            Class<?> t = param.getParameterType();
            return param.hasParameterAnnotation(CurrentPlayer.class)
                    && (t == long.class || t == Long.class || t == AuthenticatedPlayer.class);
        }

        @Override
        public Object resolveArgument(
                @NonNull MethodParameter param, ModelAndViewContainer mav, @NonNull NativeWebRequest webReq, WebDataBinderFactory binder
        ) {
            HttpServletRequest req = webReq.getNativeRequest(HttpServletRequest.class);
            Cookie cookie = req != null ? WebUtils.getCookie(req, SESSION_COOKIE_NAME) : null;
            String sessionId = cookie != null ? cookie.getValue() : null;
            if (sessionId == null || sessionId.isBlank()) {
                throw new ApiHttpException(HttpStatus.UNAUTHORIZED, "Not authenticated.");
            }
            long playerId = sessionTokens.getSessionPlayerId(sessionId)
                    .orElseThrow(() -> new ApiHttpException(HttpStatus.UNAUTHORIZED, "Session expired or invalid."));
            return param.getParameterType() == AuthenticatedPlayer.class ? new AuthenticatedPlayer(playerId, sessionId) : playerId;
        }
    }
}
