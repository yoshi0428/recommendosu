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
import com.recommendosu.backend.preset.PlayerPresetRepository;
import com.recommendosu.shared.dto.BotClassifyResponse;
import com.recommendosu.shared.dto.BotLinkDeleteResponse;
import com.recommendosu.shared.dto.BotLinkRequest;
import com.recommendosu.shared.dto.BotPlayerResponse;
import com.recommendosu.shared.dto.BotPresetDeleteResponse;
import com.recommendosu.shared.dto.BotPresetRequest;
import com.recommendosu.shared.dto.BotPresetResponse;
import com.recommendosu.shared.dto.ErrorResponse;
import com.recommendosu.shared.dto.PlayerProfile;
import com.recommendosu.shared.dto.RecommendationPageResponse;
import com.recommendosu.shared.dto.RecommendationResponse;
import com.recommendosu.shared.dto.RecommendationSettings;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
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
import java.util.UUID;

/** Discord bot endpoints protected by {@code WebMvcConfig}'s {@code X-Bot-Key} interceptor. */
@Tag(name = "Discord Bot", description = "Internal endpoints used by the Discord bot (authenticated via X-Bot-Key)")
@SecurityRequirement(name = OpenApiConfig.SECURITY_BOT_API_KEY)
@RestController
@RequestMapping("/api/v1/bot")
public class BotController {
    public static final int DEFAULT_PAGE_SIZE = 50;
    public static final int MAX_PAGE_SIZE = 100;

    private final VariantTable catalog;
    private final DiscordLinkRepository discordLinks;
    private final DiscordPresetRepository discordPresets;
    private final PlayerPresetRepository playerPresets;
    private final OsuApiClientFactory apiClientFactory;
    private final RecommenderService recommenderService;
    private final ResultCache resultCache;
    private final boolean updateScoresOnline;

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

    public BotController(
            VariantTable catalog, DiscordLinkRepository discordLinks, DiscordPresetRepository discordPresets,
            OsuApiClientFactory apiClientFactory, RecommenderService recommenderService,
            ResultCache resultCache, RecommendOsuProperties properties
    ) {
        this(catalog, discordLinks, discordPresets, null, apiClientFactory, recommenderService, resultCache, properties);
    }

    /**
     * Resolves an osu! username to its canonical player ID and username via osu! API v2.
     *
     * @param username osu! username to look up
     * @return resolved player ID and canonical username
     * @throws ApiHttpException with {@code 404 Not Found} if no osu!standard player matches
     */
    @Operation(summary = "Look up osu! player by username", description = "Queries osu! API v2 using the application token to resolve a username to its numeric player ID.")
    @ApiResponse(responseCode = "200", description = "Player found")
    @ApiResponse(responseCode = "401", description = "Invalid or missing X-Bot-Key", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "404", description = "osu! player not found", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "502", description = "Failed to communicate with osu!", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @GetMapping("/players/{username}")
    public BotPlayerResponse player(
            @Parameter(description = "osu! username") @PathVariable("username") String username
    ) {
        try {
            JsonNode user = apiClientFactory.forApplication()
                    .get("/users/" + OsuApiClient.encode(username) + "/osu", Map.of("key", "username"));
            return new BotPlayerResponse(user.get("id").asLong(), user.get("username").asString());
        } catch (OsuApiClient.OsuApiNotFoundException _) {
            throw new ApiHttpException(HttpStatus.NOT_FOUND, "osu! player '" + username + "' was not found.");
        }
    }

    @Operation(summary = "Compute player profile", description = "Returns the inferred difficulty comfort zone, mod preferences, and NM1-NM5 skill breakdown for an osu! player ID.")
    @ApiResponse(responseCode = "200", description = "Profile returned")
    @ApiResponse(responseCode = "401", description = "Invalid or missing X-Bot-Key", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "404", description = "Target osu! player not found", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @GetMapping("/players/{playerId}/profile")
    public PlayerProfile playerProfile(
            @Parameter(description = "Numeric osu! player ID") @PathVariable("playerId") long playerId
    ) {
        return recommenderService.computePlayerProfile(playerId, updateScoresOnline);
    }

    /**
     * Generates recommendations for a Discord {@code /rec} invocation, caches the full list under
     * the Discord user's namespace, and returns the first 50 rows.
     *
     * @param body recommendation settings (must include {@code player_id})
     * @param discordUserIdHeader invoking Discord user's snowflake ID for cache isolation
     * @param linkedPlayer whether the target player is the caller's linked account (enables background play-history sync)
     * @return initial 50-row recommendation response with a server-generated {@code recommendation_id}
     * @throws ApiHttpException with {@code 400 Bad Request} if {@code player_id} is missing, or {@code 422} if {@code X-Discord-User-Id} is missing/non-numeric
     */
    @Operation(summary = "Generate recommendations for Discord bot", description = "Runs recommendations for player_id, caches results isolated to X-Discord-User-Id, and returns the first 50 rows.")
    @ApiResponse(responseCode = "200", description = "Recommendations generated and cached")
    @ApiResponse(responseCode = "400", description = "Missing player_id or invalid settings", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "401", description = "Invalid or missing X-Bot-Key", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "404", description = "Target osu! player not found", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "422", description = "Missing or non-numeric X-Discord-User-Id header", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "502", description = "Failed to communicate with osu!", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @PostMapping("/recommend")
    public RecommendationResponse recommend(
            @RequestBody(required = false) RecommendationSettings body,
            @Parameter(description = "Discord snowflake ID of the invoking user", required = true)
            @RequestHeader(name = "X-Discord-User-Id", required = false) String discordUserIdHeader,
            @Parameter(description = "True when recommending for the user's own linked account (triggers background play-history sync)")
            @RequestHeader(name = "X-Linked-Player", defaultValue = "false") boolean linkedPlayer
    ) {
        long discordUserId = parseDiscordUserId(discordUserIdHeader);
        RecommendationSettings settings = body != null ? body : new RecommendationSettings();
        if (settings.playerId == null && (settings.seedBeatmapId == null || settings.seedBeatmapId.isBlank())) {
            throw new ApiHttpException(HttpStatus.BAD_REQUEST, "player_id or seed_beatmap_id is required.");
        }
        VariantTable.VariantRows rows = recommenderService.recommendForBot(settings, updateScoresOnline, linkedPlayer);
        String recommendationId = UUID.randomUUID().toString().replace("-", "");
        resultCache.store(recommendationId, "discord:" + discordUserId, rows);
        long responsePlayerId = settings.playerId != null ? settings.playerId : 0L;
        return new RecommendationResponse(recommendationId, responsePlayerId, rows.size(), 0, rows.slice(0, DEFAULT_PAGE_SIZE));
    }

    /**
     * Fetches a cached page of bot recommendations for button pagination or {@code /classify index}.
     *
     * @param recommendationId identifier returned by {@link #recommend}
     * @param discordUserIdHeader invoking Discord user's snowflake ID
     * @param offset 0-based starting row index
     * @param limit number of rows to fetch ({@code 1..100})
     * @return paginated slice of cached recommendations
     * @throws ApiHttpException with {@code 422} on invalid header/bounds, or {@code 404} if expired or owned by another Discord user
     */
    @Operation(summary = "Fetch cached bot recommendation page", description = "Returns a paginated slice (up to 100 rows) of a cached Discord bot recommendation run.")
    @ApiResponse(responseCode = "200", description = "Page returned")
    @ApiResponse(responseCode = "401", description = "Invalid or missing X-Bot-Key", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "404", description = "Recommendations expired or owned by another Discord user", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "422", description = "Invalid X-Discord-User-Id header, offset, or limit", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @GetMapping("/recommend/{recommendationId}/page")
    public RecommendationPageResponse recommendPage(
            @Parameter(description = "Recommendation run ID") @PathVariable("recommendationId") String recommendationId,
            @Parameter(description = "Discord snowflake ID of the invoking user", required = true)
            @RequestHeader(name = "X-Discord-User-Id", required = false) String discordUserIdHeader,
            @Parameter(description = "0-based starting row index") @RequestParam(name = "offset", defaultValue = "0") int offset,
            @Parameter(description = "Number of rows to return (1..100)") @RequestParam(name = "limit", defaultValue = "50") int limit
    ) {
        long discordUserId = parseDiscordUserId(discordUserIdHeader);
        RecommendController.validatePageRequest(offset, limit, MAX_PAGE_SIZE);
        ResultCache.PageResult page = resultCache.getPage(recommendationId, "discord:" + discordUserId, null, offset, limit);
        if (page == null) {
            throw new ApiHttpException(HttpStatus.NOT_FOUND, "These recommendations expired. Run /rec again.");
        }
        return new RecommendationPageResponse(recommendationId, page.totalCount(), offset, page.recommendations(), null);
    }

    /**
     * Returns precomputed NM1-NM5 tournament classifier probabilities and beatmap metadata.
     *
     * @param beatmapId numeric osu! beatmap ID
     * @return beatmap metadata and NM1-NM5 probability distribution
     * @throws ApiHttpException with {@code 404 Not Found} if the beatmap is absent from the catalog or lacks complete predictions
     */
    @Operation(summary = "Classify beatmap", description = "Returns precomputed NM1-NM5 skill slot probabilities for a ranked or loved osu!standard beatmap.")
    @ApiResponse(responseCode = "200", description = "Classification returned")
    @ApiResponse(responseCode = "401", description = "Invalid or missing X-Bot-Key", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "404", description = "Beatmap not found in catalog or has no classifier prediction", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @GetMapping("/classify/{beatmapId}")
    public BotClassifyResponse classify(
            @Parameter(description = "Numeric osu! beatmap ID") @PathVariable("beatmapId") String beatmapId
    ) {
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

    /**
     * Retrieves the osu! account linked to a Discord user.
     *
     * @param discordUserId Discord snowflake ID
     * @return linked osu! player ID and username
     * @throws ApiHttpException with {@code 404 Not Found} when no link exists
     */
    @Operation(summary = "Get linked osu! account", description = "Returns the osu! account linked to a Discord user ID.")
    @ApiResponse(responseCode = "200", description = "Linked account returned")
    @ApiResponse(responseCode = "401", description = "Invalid or missing X-Bot-Key", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "404", description = "Discord user has no linked osu! account", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @GetMapping("/links/{discordUserId}")
    public BotPlayerResponse getLink(
            @Parameter(description = "Discord snowflake ID") @PathVariable("discordUserId") long discordUserId
    ) {
        return discordLinks.getDiscordLink(discordUserId)
                .orElseThrow(() -> new ApiHttpException(HttpStatus.NOT_FOUND, "No linked osu! account."));
    }

    /**
     * Creates or replaces the osu! account link for a Discord user.
     *
     * @param discordUserId Discord snowflake ID
     * @param body target osu! player ID and username
     * @return stored player link
     */
    @Operation(summary = "Set linked osu! account", description = "Creates or updates the osu! account linked to a Discord user ID.")
    @ApiResponse(responseCode = "200", description = "Link saved")
    @ApiResponse(responseCode = "401", description = "Invalid or missing X-Bot-Key", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "422", description = "Malformed request body", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @PutMapping("/links/{discordUserId}")
    public BotPlayerResponse setLink(
            @Parameter(description = "Discord snowflake ID") @PathVariable("discordUserId") long discordUserId,
            @RequestBody BotLinkRequest body
    ) {
        return discordLinks.setDiscordLink(discordUserId, body.playerId(), body.username());
    }

    /**
     * Removes any osu! account link stored for a Discord user.
     *
     * @param discordUserId Discord snowflake ID
     * @return deletion result indicating whether a row existed
     */
    @Operation(summary = "Delete linked osu! account", description = "Removes the stored osu! link for a Discord user ID.")
    @ApiResponse(responseCode = "200", description = "Deletion result returned")
    @ApiResponse(responseCode = "401", description = "Invalid or missing X-Bot-Key", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @DeleteMapping("/links/{discordUserId}")
    public BotLinkDeleteResponse deleteLink(
            @Parameter(description = "Discord snowflake ID") @PathVariable("discordUserId") long discordUserId
    ) {
        return new BotLinkDeleteResponse(discordLinks.deleteDiscordLink(discordUserId));
    }

    /**
     * Lists all saved filter presets for a Discord user.
     *
     * @param discordUserId Discord snowflake ID
     * @return ordered list of saved presets
     */
    @Operation(summary = "List Discord user presets", description = "Returns all named filter presets saved by a Discord user.")
    @ApiResponse(responseCode = "200", description = "Presets returned")
    @ApiResponse(responseCode = "401", description = "Invalid or missing X-Bot-Key", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @GetMapping("/presets/{discordUserId}")
    public List<BotPresetResponse> listPresets(
            @Parameter(description = "Discord snowflake ID") @PathVariable("discordUserId") long discordUserId
    ) {
        Long linkedPlayerId = resolveLinkedPlayerForPresets(discordUserId);
        if (linkedPlayerId != null) {
            return playerPresets.listPresets(linkedPlayerId);
        }
        return discordPresets.listPresets(discordUserId);
    }

    @Operation(summary = "Get Discord user preset", description = "Returns a single named filter preset (matched case-insensitively) for a Discord user.")
    @ApiResponse(responseCode = "200", description = "Preset returned")
    @ApiResponse(responseCode = "401", description = "Invalid or missing X-Bot-Key", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "404", description = "Preset not found", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @GetMapping("/presets/{discordUserId}/{name}")
    public BotPresetResponse getPreset(
            @Parameter(description = "Discord snowflake ID") @PathVariable("discordUserId") long discordUserId,
            @Parameter(description = "Preset name") @PathVariable("name") String name
    ) {
        Long linkedPlayerId = resolveLinkedPlayerForPresets(discordUserId);
        java.util.Optional<BotPresetResponse> found = linkedPlayerId != null
                ? playerPresets.getPreset(linkedPlayerId, name)
                : discordPresets.getPreset(discordUserId, name);
        return found.orElseThrow(() -> new ApiHttpException(HttpStatus.NOT_FOUND, "Preset '" + name + "' was not found."));
    }

    @Operation(summary = "Save Discord user preset", description = "Creates or updates a named filter preset for a Discord user (matched case-insensitively).")
    @ApiResponse(responseCode = "200", description = "Preset saved")
    @ApiResponse(responseCode = "400", description = "Invalid preset name or settings", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "401", description = "Invalid or missing X-Bot-Key", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @PutMapping("/presets/{discordUserId}")
    public BotPresetResponse savePreset(
            @Parameter(description = "Discord snowflake ID") @PathVariable("discordUserId") long discordUserId,
            @RequestBody BotPresetRequest body
    ) {
        if (body == null) {
            throw new ApiHttpException(HttpStatus.BAD_REQUEST, "Preset body is required.");
        }
        Long linkedPlayerId = resolveLinkedPlayerForPresets(discordUserId);
        if (linkedPlayerId != null) {
            return playerPresets.savePreset(linkedPlayerId, body.name(), body.settings());
        }
        return discordPresets.savePreset(discordUserId, body.name(), body.settings());
    }

    @Operation(summary = "Delete Discord user preset", description = "Deletes a named filter preset (matched case-insensitively) for a Discord user.")
    @ApiResponse(responseCode = "200", description = "Deletion result returned")
    @ApiResponse(responseCode = "401", description = "Invalid or missing X-Bot-Key", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @DeleteMapping("/presets/{discordUserId}/{name}")
    public BotPresetDeleteResponse deletePreset(
            @Parameter(description = "Discord snowflake ID") @PathVariable("discordUserId") long discordUserId,
            @Parameter(description = "Preset name") @PathVariable("name") String name
    ) {
        Long linkedPlayerId = resolveLinkedPlayerForPresets(discordUserId);
        boolean deleted = linkedPlayerId != null
                ? playerPresets.deletePreset(linkedPlayerId, name)
                : discordPresets.deletePreset(discordUserId, name);
        return new BotPresetDeleteResponse(deleted);
    }

    private Long resolveLinkedPlayerForPresets(long discordUserId) {
        if (playerPresets == null) {
            return null;
        }
        return discordLinks.getDiscordLink(discordUserId)
                .map(link -> {
                    playerPresets.migrateFromDiscordPresets(discordUserId, link.playerId());
                    return link.playerId();
                })
                .orElse(null);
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
