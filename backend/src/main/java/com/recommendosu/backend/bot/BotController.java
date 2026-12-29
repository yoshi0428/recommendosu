package com.recommendosu.backend.bot;

import com.recommendosu.backend.recommend.RecommendController;
import com.recommendosu.backend.web.ApiHttpException;

import tools.jackson.databind.JsonNode;
import com.recommendosu.backend.recommend.ResultCache;
import com.recommendosu.backend.web.OpenApiConfig;
import com.recommendosu.backend.config.RecommendOsuProperties;
import com.recommendosu.backend.recommend.RecommenderService;
import com.recommendosu.backend.catalog.VariantTable;
import com.recommendosu.backend.osu.OsuApiClient;
import com.recommendosu.backend.osu.OsuApiClientFactory;
import com.recommendosu.backend.preset.AbstractPresetRepository;
import com.recommendosu.backend.preset.PlayerPresetRepository;
import com.recommendosu.shared.dto.BotClassifyResponse;
import com.recommendosu.shared.dto.BotLinkRequest;
import com.recommendosu.shared.dto.BotPlayerResponse;
import com.recommendosu.shared.dto.DeleteResponse;
import com.recommendosu.shared.dto.PlayerProfile;
import com.recommendosu.shared.dto.PresetRequest;
import com.recommendosu.shared.dto.PresetResponse;
import com.recommendosu.shared.dto.RecommendationPageResponse;
import com.recommendosu.shared.dto.RecommendationResponse;
import com.recommendosu.shared.dto.RecommendationSettings;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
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

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Discord bot endpoints protected by {@code WebMvcConfig}'s {@code X-Bot-Key} interceptor. */
@Tag(name = "Discord Bot", description = "Internal endpoints used by the Discord bot (authenticated via X-Bot-Key)")
@SecurityRequirement(name = OpenApiConfig.SECURITY_BOT_API_KEY)
@RestController
@RequestMapping("/api/v1/bot")
public class BotController {
    public static final int DEFAULT_PAGE_SIZE = 50;
    public static final int MAX_PAGE_SIZE = 100;
    /** Caps cached Discord recommendation rows (40 pages of 50) since bot users never search cached runs. */
    public static final int MAX_BOT_RESULT_LIMIT = 2_000;

    private final VariantTable catalog;
    private final DiscordLinkRepository discordLinks;
    private final DiscordPresetRepository discordPresets;
    private final PlayerPresetRepository playerPresets;
    private final OsuApiClientFactory apiClientFactory;
    private final RecommenderService recommenderService;
    private final ResultCache resultCache;
    private final boolean updateScoresOnline;
    private final Set<Long> migratedDiscordUsers = ConcurrentHashMap.newKeySet();

    private record PresetTarget(AbstractPresetRepository repo, long ownerId) {}

    @Autowired
    public BotController(
            VariantTable catalog, DiscordLinkRepository discordLinks, DiscordPresetRepository discordPresets,
            PlayerPresetRepository playerPresets, OsuApiClientFactory apiClientFactory,
            RecommenderService recommenderService, ResultCache resultCache, RecommendOsuProperties properties
    ) {
        this.catalog = catalog;
        this.discordLinks = discordLinks;
        this.discordPresets = discordPresets;
        this.playerPresets = playerPresets;
        this.apiClientFactory = apiClientFactory;
        this.recommenderService = recommenderService;
        this.resultCache = resultCache;
        this.updateScoresOnline = properties.updateScoresOnline();
    }

    @Operation(summary = "Look up osu! player by username")
    @GetMapping("/players/{username}")
    public BotPlayerResponse player(@PathVariable("username") String username) {
        try {
            JsonNode user = apiClientFactory.forApplication()
                    .get("/users/" + OsuApiClient.encode(username) + "/osu", Map.of("key", "username"));
            return new BotPlayerResponse(user.get("id").asLong(), user.get("username").asString());
        } catch (OsuApiClient.OsuApiNotFoundException _) {
            throw new ApiHttpException(HttpStatus.NOT_FOUND, "osu! player '" + username + "' was not found.");
        }
    }

    @Operation(summary = "Compute player profile")
    @GetMapping("/players/{playerId}/profile")
    public PlayerProfile playerProfile(@PathVariable("playerId") long playerId) {
        return recommenderService.computePlayerProfile(playerId, updateScoresOnline);
    }

    @Operation(summary = "Generate recommendations for Discord bot")
    @PostMapping("/recommend")
    public RecommendationResponse recommend(
            @RequestBody(required = false) RecommendationSettings body,
            @RequestHeader(name = "X-Discord-User-Id", required = false) String discordUserIdHeader,
            @RequestHeader(name = "X-Linked-Player", defaultValue = "false") boolean linkedPlayer
    ) {
        long discordUserId = parseDiscordUserId(discordUserIdHeader);
        RecommendationSettings settings = body != null ? body : new RecommendationSettings();
        if (settings.playerId == null && (settings.seedBeatmapId == null || settings.seedBeatmapId.isBlank())) {
            throw new ApiHttpException(HttpStatus.BAD_REQUEST, "player_id or seed_beatmap_id is required.");
        }
        if (settings.limit > MAX_BOT_RESULT_LIMIT) {
            settings.limit = MAX_BOT_RESULT_LIMIT;
        }
        VariantTable.VariantRows rows = recommenderService.recommendForBot(settings, updateScoresOnline, linkedPlayer);
        String recommendationId = UUID.randomUUID().toString().replace("-", "");
        resultCache.store(recommendationId, "discord:" + discordUserId, rows);
        long responsePlayerId = settings.playerId != null ? settings.playerId : 0L;
        return new RecommendationResponse(recommendationId, responsePlayerId, rows.size(), 0, rows.slice(0, DEFAULT_PAGE_SIZE));
    }

    @Operation(summary = "Fetch cached bot recommendation page")
    @GetMapping("/recommend/{recommendationId}/page")
    public RecommendationPageResponse recommendPage(
            @PathVariable("recommendationId") String recommendationId,
            @RequestHeader(name = "X-Discord-User-Id", required = false) String discordUserIdHeader,
            @RequestParam(name = "offset", defaultValue = "0") int offset,
            @RequestParam(name = "limit", defaultValue = "50") int limit
    ) {
        long discordUserId = parseDiscordUserId(discordUserIdHeader);
        RecommendController.validatePageRequest(offset, limit, MAX_PAGE_SIZE);
        ResultCache.PageResult page = resultCache.getPage(recommendationId, "discord:" + discordUserId, null, offset, limit);
        if (page == null) {
            throw new ApiHttpException(HttpStatus.NOT_FOUND, "These recommendations expired. Run /rec again.");
        }
        return new RecommendationPageResponse(recommendationId, page.totalCount(), offset, page.recommendations(), null);
    }

    @Operation(summary = "Classify beatmap")
    @GetMapping("/classify/{beatmapId}")
    public BotClassifyResponse classify(@PathVariable("beatmapId") String beatmapId) {
        try {
            BotClassifyResponse response = catalog.classifyBeatmap(beatmapId);
            if (response == null) {
                throw new ApiHttpException(HttpStatus.NOT_FOUND,
                        "Beatmap not found in the osu!standard catalog.");
            }
            return response;
        } catch (VariantTable.NoPredictionException exc) {
            throw new ApiHttpException(HttpStatus.NOT_FOUND, exc.getMessage());
        }
    }

    @Operation(summary = "Get linked osu! account")
    @GetMapping("/links/{discordUserId}")
    public BotPlayerResponse getLink(@PathVariable("discordUserId") long discordUserId) {
        return discordLinks.getDiscordLink(discordUserId)
                .orElseThrow(() -> new ApiHttpException(HttpStatus.NOT_FOUND, "No linked osu! account."));
    }

    @Operation(summary = "Set linked osu! account")
    @PutMapping("/links/{discordUserId}")
    public BotPlayerResponse setLink(
            @PathVariable("discordUserId") long discordUserId,
            @RequestBody BotLinkRequest body
    ) {
        BotPlayerResponse linked = discordLinks.setDiscordLink(discordUserId, body.playerId(), body.username());
        if (playerPresets != null) {
            playerPresets.migrateFromDiscordPresets(discordUserId, linked.playerId());
            migratedDiscordUsers.add(discordUserId);
        }
        return linked;
    }

    @Operation(summary = "Delete linked osu! account")
    @DeleteMapping("/links/{discordUserId}")
    public DeleteResponse deleteLink(@PathVariable("discordUserId") long discordUserId) {
        migratedDiscordUsers.remove(discordUserId);
        return new DeleteResponse(discordLinks.deleteDiscordLink(discordUserId));
    }

    @Operation(summary = "List Discord user presets")
    @GetMapping("/presets/{discordUserId}")
    public List<PresetResponse> listPresets(@PathVariable("discordUserId") long discordUserId) {
        PresetTarget target = resolvePresetTarget(discordUserId);
        return target.repo().listPresets(target.ownerId());
    }

    @Operation(summary = "Get Discord user preset")
    @GetMapping("/presets/{discordUserId}/{name}")
    public PresetResponse getPreset(
            @PathVariable("discordUserId") long discordUserId,
            @PathVariable("name") String name
    ) {
        PresetTarget target = resolvePresetTarget(discordUserId);
        return target.repo().getPreset(target.ownerId(), name)
                .orElseThrow(() -> new ApiHttpException(HttpStatus.NOT_FOUND, "Preset '" + name + "' was not found."));
    }

    @Operation(summary = "Save Discord user preset")
    @PutMapping("/presets/{discordUserId}")
    public PresetResponse savePreset(
            @PathVariable("discordUserId") long discordUserId,
            @RequestBody PresetRequest body
    ) {
        if (body == null) {
            throw new ApiHttpException(HttpStatus.BAD_REQUEST, "Preset body is required.");
        }
        PresetTarget target = resolvePresetTarget(discordUserId);
        return target.repo().savePreset(target.ownerId(), body.name(), body.settings());
    }

    @Operation(summary = "Delete Discord user preset")
    @DeleteMapping("/presets/{discordUserId}/{name}")
    public DeleteResponse deletePreset(
            @PathVariable("discordUserId") long discordUserId,
            @PathVariable("name") String name
    ) {
        PresetTarget target = resolvePresetTarget(discordUserId);
        return new DeleteResponse(target.repo().deletePreset(target.ownerId(), name));
    }

    private PresetTarget resolvePresetTarget(long discordUserId) {
        if (playerPresets != null) {
            var link = discordLinks.getDiscordLink(discordUserId);
            if (link.isPresent()) {
                long playerId = link.get().playerId();
                if (migratedDiscordUsers.add(discordUserId)) {
                    playerPresets.migrateFromDiscordPresets(discordUserId, playerId);
                }
                return new PresetTarget(playerPresets, playerId);
            }
        }
        return new PresetTarget(discordPresets, discordUserId);
    }

    private static long parseDiscordUserId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ApiHttpException(HttpStatus.UNPROCESSABLE_CONTENT, "Missing X-Discord-User-Id header.");
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException _) {
            throw new ApiHttpException(HttpStatus.UNPROCESSABLE_CONTENT, "Invalid X-Discord-User-Id header.");
        }
    }
}
