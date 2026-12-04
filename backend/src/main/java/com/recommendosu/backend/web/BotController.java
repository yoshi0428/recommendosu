package com.recommendosu.backend.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.recommendosu.backend.cache.ResultCache;
import com.recommendosu.backend.config.RecommendOsuProperties;
import com.recommendosu.backend.core.RecommenderService;
import com.recommendosu.backend.core.VariantTable;
import com.recommendosu.backend.osu.OsuApiClient;
import com.recommendosu.backend.osu.OsuApiClientFactory;
import com.recommendosu.backend.store.DiscordLinkRepository;
import com.recommendosu.shared.dto.BotClassifyResponse;
import com.recommendosu.shared.dto.BotLinkDeleteResponse;
import com.recommendosu.shared.dto.BotLinkRequest;
import com.recommendosu.shared.dto.BotPlayerResponse;
import com.recommendosu.shared.dto.RecommendationPageResponse;
import com.recommendosu.shared.dto.RecommendationResponse;
import com.recommendosu.shared.dto.RecommendationSettings;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/** Discord bot endpoints protected by {@code WebMvcConfig}'s {@code X-Bot-Key} interceptor. */
@RestController
@RequestMapping("/api/v1/bot")
public class BotController {
    public static final int DEFAULT_PAGE_SIZE = 50;
    public static final int MAX_PAGE_SIZE = 100;

    private final VariantTable catalog;
    private final DiscordLinkRepository discordLinks;
    private final OsuApiClientFactory apiClientFactory;
    private final RecommenderService recommenderService;
    private final ResultCache resultCache;
    private final boolean updateScoresOnline;

    public BotController(
            VariantTable catalog, DiscordLinkRepository discordLinks, OsuApiClientFactory apiClientFactory,
            RecommenderService recommenderService, ResultCache resultCache, RecommendOsuProperties properties) {
        this.catalog = catalog;
        this.discordLinks = discordLinks;
        this.apiClientFactory = apiClientFactory;
        this.recommenderService = recommenderService;
        this.resultCache = resultCache;
        this.updateScoresOnline = properties.updateScoresOnline();
    }

    @GetMapping("/players/{username}")
    public BotPlayerResponse player(@PathVariable("username") String username) {
        try {
            JsonNode user = apiClientFactory.forApplication()
                    .get("/users/" + OsuApiClient.encode(username) + "/osu", Map.of("key", "username"));
            return new BotPlayerResponse(user.get("id").asLong(), user.get("username").asText());
        } catch (OsuApiClient.OsuApiNotFoundException exc) {
            throw new ApiHttpException(HttpStatus.NOT_FOUND, "osu! player '" + username + "' was not found.");
        }
    }

    @PostMapping("/recommend")
    public RecommendationResponse recommend(
            @RequestBody(required = false) RecommendationSettings body,
            @RequestHeader(name = "X-Discord-User-Id", required = false) String discordUserIdHeader,
            @RequestHeader(name = "X-Linked-Player", defaultValue = "false") boolean linkedPlayer) {
        long discordUserId = parseDiscordUserId(discordUserIdHeader);
        RecommendationSettings settings = body != null ? body : new RecommendationSettings();
        if (settings.playerId == null) {
            throw new ApiHttpException(HttpStatus.BAD_REQUEST, "player_id is required.");
        }
        VariantTable.VariantRows rows = recommenderService.recommendForBot(settings, updateScoresOnline, linkedPlayer);
        String recommendationId = UUID.randomUUID().toString().replace("-", "");
        resultCache.store(recommendationId, "discord:" + discordUserId, rows);
        return new RecommendationResponse(
                recommendationId, settings.playerId, rows.size(), 0, rows.slice(0, DEFAULT_PAGE_SIZE));
    }

    @GetMapping("/recommend/{recommendationId}/page")
    public RecommendationPageResponse recommendPage(
            @PathVariable("recommendationId") String recommendationId,
            @RequestHeader(name = "X-Discord-User-Id", required = false) String discordUserIdHeader,
            @RequestParam(name = "offset", defaultValue = "0") int offset,
            @RequestParam(name = "limit", defaultValue = "50") int limit) {
        long discordUserId = parseDiscordUserId(discordUserIdHeader);
        RecommendController.validatePageRequest(offset, limit, MAX_PAGE_SIZE);
        ResultCache.PageResult page = resultCache.getPage(
                recommendationId, "discord:" + discordUserId, null, offset, limit);
        if (page == null) {
            throw new ApiHttpException(HttpStatus.NOT_FOUND, "These recommendations expired. Run /rec again.");
        }
        return new RecommendationPageResponse(
                recommendationId, page.totalCount(), offset, page.recommendations(), null);
    }

    @GetMapping("/classify/{beatmapId}")
    public BotClassifyResponse classify(@PathVariable("beatmapId") String beatmapId) {
        try {
            BotClassifyResponse response = catalog.classifyBeatmap(beatmapId);
            if (response == null) {
                throw new ApiHttpException(HttpStatus.NOT_FOUND,
                        "Beatmap not found. Only ranked and loved osu!standard maps are in the database.");
            }
            return response;
        } catch (VariantTable.NoPredictionException exc) {
            throw new ApiHttpException(HttpStatus.NOT_FOUND, exc.getMessage());
        }
    }

    @GetMapping("/links/{discordUserId}")
    public BotPlayerResponse getLink(@PathVariable("discordUserId") long discordUserId) {
        return discordLinks.getDiscordLink(discordUserId)
                .orElseThrow(() -> new ApiHttpException(HttpStatus.NOT_FOUND, "No linked osu! account."));
    }

    @PutMapping("/links/{discordUserId}")
    public BotPlayerResponse setLink(
            @PathVariable("discordUserId") long discordUserId, @RequestBody BotLinkRequest body) {
        return discordLinks.setDiscordLink(discordUserId, body.playerId(), body.username());
    }

    @DeleteMapping("/links/{discordUserId}")
    public BotLinkDeleteResponse deleteLink(@PathVariable("discordUserId") long discordUserId) {
        return new BotLinkDeleteResponse(discordLinks.deleteDiscordLink(discordUserId));
    }

    private static long parseDiscordUserId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ApiHttpException(HttpStatus.UNPROCESSABLE_ENTITY, "Missing X-Discord-User-Id header.");
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException exc) {
            throw new ApiHttpException(HttpStatus.UNPROCESSABLE_ENTITY, "Invalid X-Discord-User-Id header.");
        }
    }
}
