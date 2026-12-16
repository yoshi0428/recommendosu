package com.recommendosu.backend.config;

import com.recommendosu.backend.controller.CurrentPlayer;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;
import org.springdoc.core.utils.SpringDocUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/**
 * Configures Springdoc OpenAPI 3 / Swagger UI metadata and security schemes.
 *
 * <p>Exposes the generated OpenAPI document at {@code /openapi.json} and interactive Swagger UI
 * at {@code /docs} (configured in {@code application.yml}).
 */
@Configuration
public class OpenApiConfig {
    public static final String SECURITY_SESSION_COOKIE = "sessionCookie";
    public static final String SECURITY_BOT_API_KEY = "botApiKey";

    static {
        // @CurrentPlayer is resolved from the session_id cookie by WebMvcConfig, not from request parameters.
        SpringDocUtils.getConfig().addAnnotationsToIgnore(CurrentPlayer.class);
    }

    /**
     * Builds the root OpenAPI 3 specification metadata, relative server URL, and security schemes.
     *
     * @return configured {@link OpenAPI} definition used by Springdoc
     */
    @Bean
    public OpenAPI recommendOsuOpenApi() {
        Components components = new Components()
                .addSecuritySchemes(
                        SECURITY_SESSION_COOKIE,
                        new SecurityScheme()
                                .type(SecurityScheme.Type.APIKEY)
                                .in(SecurityScheme.In.COOKIE)
                                .name(WebMvcConfig.SESSION_COOKIE_NAME)
                                .description("HTTP-only browser session cookie issued by /api/v1/auth/osu/callback.")
                )
                .addSecuritySchemes(
                        SECURITY_BOT_API_KEY,
                        new SecurityScheme()
                                .type(SecurityScheme.Type.APIKEY)
                                .in(SecurityScheme.In.HEADER)
                                .name(WebMvcConfig.BOT_KEY_HEADER)
                                .description("Shared secret header authenticating Discord bot requests to /api/v1/bot/**.")
                );

        return new OpenAPI()
                .info(new Info()
                        .title("recommendosu API")
                        .version("v1")
                        .description("HTTP API for the recommendosu osu! beatmap recommender, OAuth2 session management, feedback tracking, and Discord bot."))
                // Relative server URL ensures Swagger UI "Try it out" works behind both localhost and HTTPS nginx proxies.
                .servers(List.of(new Server().url("/").description("Current host")))
                .components(components);
    }
}
