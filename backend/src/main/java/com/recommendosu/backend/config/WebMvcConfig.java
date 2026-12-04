package com.recommendosu.backend.config;

import com.recommendosu.backend.store.SessionTokenRepository;
import com.recommendosu.backend.web.ApiHttpException;
import com.recommendosu.backend.web.AuthenticatedPlayer;
import com.recommendosu.backend.web.CurrentPlayer;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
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
    public static final String BOT_KEY_HEADER = "X-Bot-Key";
    public static final String SESSION_COOKIE_NAME = "session_id";

    private final RecommendOsuProperties config;
    private final SessionTokenRepository sessionTokens;

    public WebMvcConfig(RecommendOsuProperties config, SessionTokenRepository sessionTokens) {
        this.config = config;
        this.sessionTokens = sessionTokens;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new BotApiKeyInterceptor(config)).addPathPatterns("/api/v1/bot/**");
    }

    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(new CurrentPlayerArgumentResolver(sessionTokens));
    }

    private record BotApiKeyInterceptor(RecommendOsuProperties config) implements HandlerInterceptor {
        @Override
        public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
            String expected = config.botApiKey(), botKey = req.getHeader(BOT_KEY_HEADER);
            if (expected == null || expected.isEmpty() || botKey == null
                    || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), botKey.getBytes(StandardCharsets.UTF_8))) {
                throw new ApiHttpException(HttpStatus.UNAUTHORIZED, "Invalid bot API key.");
            }
            return true;
        }
    }

    private record CurrentPlayerArgumentResolver(SessionTokenRepository sessionTokens) implements HandlerMethodArgumentResolver {
        @Override
        public boolean supportsParameter(MethodParameter param) {
            Class<?> t = param.getParameterType();
            return param.hasParameterAnnotation(CurrentPlayer.class)
                    && (t == long.class || t == Long.class || t == AuthenticatedPlayer.class);
        }

        @Override
        public Object resolveArgument(
                MethodParameter param, ModelAndViewContainer mav, NativeWebRequest webReq, WebDataBinderFactory binder) {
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
