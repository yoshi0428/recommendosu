package com.recommendosu.bot;

import com.recommendosu.shared.dto.BotClassifyResponse;
import com.recommendosu.shared.dto.BotPlayerResponse;
import com.recommendosu.shared.dto.PresetResponse;
import com.recommendosu.shared.dto.PlayerProfile;
import com.recommendosu.shared.dto.Recommendation;
import com.recommendosu.shared.dto.RecommendationPageResponse;
import com.recommendosu.shared.dto.RecommendationResponse;
import com.recommendosu.shared.dto.RecommendationSettings;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.jetbrains.annotations.NotNull;

import java.awt.Color;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Stateless JDA 6 Discord bot supporting {@code /rec}, {@code /preset}, {@code /link}, {@code /unlink},
 * {@code /classify}, {@code /changelog}, and {@code /help}, with 4-button pagination,
 * 50-row chunk prefetch, 10-minute view expiry, and 10s per-user {@code /rec} cooldown.
 */
public final class RecommendOsuBot extends ListenerAdapter {
    private static final Logger log = LoggerFactory.getLogger(RecommendOsuBot.class);

    public static final int RECOMMENDATIONS_PER_PAGE = 5;
    public static final int RECOMMENDATION_CHUNK_SIZE = 50;
    public static final long VIEW_TIMEOUT_MS = 10L * 60L * 1000L;
    public static final long REC_COOLDOWN_MS = 10_000L;
    public static final Color EMBED_COLOR = new Color(0xFF66AA);
    public static final String SITE_HOST = "recommendosu.com";
    static final String OSU_USER_URL = "https://osu.ppy.sh/users/";
    static final String OSU_AVATAR_URL = "https://a.ppy.sh/";
    private static final String PRESET_DELETE_CONFIRM_PREFIX = "presetdel:confirm:";
    private static final String PRESET_DELETE_CANCEL_PREFIX = "presetdel:cancel:";
    private static final int MAX_AUTOCOMPLETE_CHOICES = 25;

    private final BackendClient backend;
    private final Map<Long, String> lastRecommendationIds = new ConcurrentHashMap<>();
    private final Map<Long, Long> recCooldownUntilMs = new ConcurrentHashMap<>();
    private final Map<String, PaginationSession> activeViews = new ConcurrentHashMap<>();
    private final Map<String, PendingPresetDelete> pendingPresetDeletes = new ConcurrentHashMap<>();

    /**
     * Creates a bot listener backed by the given HTTP backend client.
     *
     * @param backend stateless HTTP client targeting the backend service
     */
    public RecommendOsuBot(BackendClient backend) {
        this.backend = backend;
    }

    /**
     * Builds the full Discord slash-command definitions synced either to a dev guild or globally.
     *
     * @return immutable list of JDA {@link CommandData} definitions
     */
    public static List<CommandData> buildCommands() {
        return BotCommands.buildCommands();
    }

    /**
     * Dispatches incoming Discord slash commands onto virtual threads so blocking backend HTTP calls
     * never stall JDA's WebSocket event thread.
     *
     * @param event incoming JDA slash command event
     */
    @Override
    public void onSlashCommandInteraction(@NotNull SlashCommandInteractionEvent event) {
        Thread.ofVirtual().start(() -> {
            try {
                switch (event.getName()) {
                    case "rec" -> handleRec(event);
                    case BotCommands.CMD_PRESET -> handlePreset(event);
                    case "link" -> handleLink(event);
                    case "unlink" -> handleUnlink(event);
                    case "classify" -> handleClassify(event);
                    case "profile" -> handleProfile(event);
                    case "similar" -> handleSimilar(event);
                    case "changelog" -> handleChangelog(event);
                    case "help" -> handleHelp(event);
                    default -> event.reply("Unknown command.").setEphemeral(true).queue();
                }
            } catch (BotOptions.OptionException | BackendClient.BackendException e) {
                replyError(event, e.getMessage());
            } catch (Exception e) {
                log.error("Command /{} failed", event.getName(), e);
                replyError(event, "Something went wrong running that command.");
            }
        });
    }

    /**
     * Provides live autocomplete suggestions for saved preset names in {@code /rec preset:}
     * and {@code /preset delete name:}.
     *
     * @param event incoming JDA autocomplete event
     */
    @Override
    public void onCommandAutoCompleteInteraction(@NotNull CommandAutoCompleteInteractionEvent event) {
        boolean isRecPreset = "rec".equals(event.getName()) && BotCommands.CMD_PRESET.equals(event.getFocusedOption().getName());
        boolean isDeletePreset = BotCommands.CMD_PRESET.equals(event.getName())
                && BotCommands.SUBCMD_DELETE.equals(event.getSubcommandName())
                && "name".equals(event.getFocusedOption().getName());
        if (!isRecPreset && !isDeletePreset) {
            return;
        }
        String query = event.getFocusedOption().getValue().trim().toLowerCase(Locale.ROOT);
        long userId = event.getUser().getIdLong();
        Thread.ofVirtual().start(() -> {
            try {
                List<Command.Choice> choices = backend.listPresets(userId).stream()
                        .map(PresetResponse::name)
                        .filter(name -> query.isEmpty() || name.toLowerCase(Locale.ROOT).contains(query))
                        .limit(MAX_AUTOCOMPLETE_CHOICES)
                        .map(name -> new Command.Choice(name, name))
                        .toList();
                event.replyChoices(choices).queue();
            } catch (Exception e) {
                log.debug("Preset autocomplete failed for user {}", userId, e);
                event.replyChoices(List.of()).queue();
            }
        });
    }

    /**
     * Handles {@code /rec} pagination and {@code /preset delete} confirmation button clicks,
     * enforcing view expiry and command-owner isolation.
     *
     * @param event incoming JDA button interaction event
     */
    @Override
    public void onButtonInteraction(ButtonInteractionEvent event) {
        String componentId = event.getComponentId();
        if (componentId.startsWith(PRESET_DELETE_CONFIRM_PREFIX) || componentId.startsWith(PRESET_DELETE_CANCEL_PREFIX)) {
            handlePresetDeleteButton(event, componentId);
            return;
        }
        Optional<PaginationSession.ParsedButtonAction> parsed = PaginationSession.Action.parseCustomId(componentId);
        if (parsed.isEmpty()) {
            return;
        }
        String recId = parsed.get().recommendationId();
        PaginationSession.Action action = parsed.get().action();
        PaginationSession session = activeViews.get(recId);
        if (session == null || session.isExpired()) {
            activeViews.remove(recId);
            event.reply("These recommendations expired. Run /rec again.").setEphemeral(true).queue();
            return;
        }
        if (event.getUser().getIdLong() != session.ownerId) {
            event.reply("These are someone else's recommendations. Run /rec for your own.").setEphemeral(true).queue();
            return;
        }
        runButtonAsync(event, "Pagination failed", "Something went wrong turning the page.", () -> {
            PaginationSession.RenderedPage rendered = session.turnPage(backend, action);
            event.editMessageEmbeds(rendered.embed()).setComponents(rendered.buttons()).queue();
        });
    }

    private void handleRec(SlashCommandInteractionEvent event) {
        long userId = event.getUser().getIdLong();
        long now = System.currentTimeMillis();
        Long cooldownUntil = recCooldownUntilMs.get(userId);
        if (cooldownUntil != null && cooldownUntil > now) {
            long retrySec = Math.max(1L, Math.round((cooldownUntil - now) / 1000.0));
            event.reply("Slow down a little: try again in " + retrySec + "s.").setEphemeral(true).queue();
            return;
        }

        // Validate options before deferring so mistakes get an ephemeral reply.
        FilterArgs filters = extractFilterArgs(event);
        String presetArg = opt(event, BotCommands.CMD_PRESET, OptionMapping::getAsString);
        RecommendationSettings settings = (presetArg != null && !presetArg.isBlank())
                ? filters.applyTo(requirePreset(userId, presetArg).settings())
                : filters.toSettings();

        PendingPlayerTarget pendingTarget = prepareTargetPlayer(event, userId);

        recCooldownUntilMs.put(userId, now + REC_COOLDOWN_MS);
        event.deferReply().complete();

        BotPlayerResponse target = pendingTarget.resolve(backend);
        settings.playerId = target.playerId();
        boolean ownAccount = pendingTarget.isOwnAccount(target);

        RecommendationResponse result = backend.recommend(settings, userId, ownAccount);
        publishRecommendations(
                event, userId, target.playerId(), result,
                "No maps matched those options for **" + BotFormatter.escapeMarkdown(target.username()) + "**. Try loosening the filters.",
                target::username);
    }

    private void handlePreset(SlashCommandInteractionEvent event) {
        String subcommand = event.getSubcommandName();
        if (subcommand == null) {
            throw new BotOptions.OptionException("Choose a subcommand: `/preset save`, `/preset list`, or `/preset delete`.");
        }
        switch (subcommand) {
            case "save" -> handlePresetSave(event);
            case "list" -> handlePresetList(event);
            case BotCommands.SUBCMD_DELETE -> handlePresetDelete(event);
            default -> throw new BotOptions.OptionException("Unknown preset subcommand.");
        }
    }

    private void handlePresetSave(SlashCommandInteractionEvent event) {
        String name = BotOptions.validatePresetName(opt(event, "name", OptionMapping::getAsString));
        RecommendationSettings settings = extractFilterArgs(event).toSettings();

        event.deferReply(true).complete();
        PresetResponse saved = backend.savePreset(event.getUser().getIdLong(), name, settings);
        String summary = BotFormatter.summarizePresetSettings(saved.settings());
        MessageEmbed embed = new EmbedBuilder()
                .setTitle("Saved preset: " + saved.name())
                .setDescription(summary + "\n\nUse it with `/rec preset: " + saved.name() + "`.")
                .setColor(EMBED_COLOR)
                .build();
        event.getHook().sendMessageEmbeds(embed).setEphemeral(true).queue();
    }

    private void handlePresetList(SlashCommandInteractionEvent event) {
        event.deferReply(true).complete();
        List<PresetResponse> presets = backend.listPresets(event.getUser().getIdLong());
        if (presets.isEmpty()) {
            event.getHook().sendMessage(
                    "You don't have any saved presets yet. Create one with `/preset save name: DT Farm mods: DT status: Ranked`.")
                    .setEphemeral(true).queue();
            return;
        }
        StringBuilder desc = new StringBuilder();
        for (PresetResponse preset : presets) {
            String line = "**" + BotFormatter.escapeMarkdown(preset.name()) + "** — "
                    + BotFormatter.summarizePresetSettings(preset.settings()) + "\n";
            if (desc.length() + line.length() > 3900) {
                desc.append("…and more.");
                break;
            }
            desc.append(line);
        }
        MessageEmbed embed = new EmbedBuilder()
                .setTitle("Your saved presets (" + presets.size() + ")")
                .setDescription(desc.toString().strip())
                .setFooter("Run /rec preset:<name> to use one, or /preset delete to remove one.")
                .setColor(EMBED_COLOR)
                .build();
        event.getHook().sendMessageEmbeds(embed).setEphemeral(true).queue();
    }

    private void handlePresetDelete(SlashCommandInteractionEvent event) {
        String name = BotOptions.validatePresetName(opt(event, "name", OptionMapping::getAsString));
        long userId = event.getUser().getIdLong();
        event.deferReply(true).complete();

        PresetResponse existing = requirePreset(userId, name);

        String token = UUID.randomUUID().toString().replace("-", "");
        pendingPresetDeletes.put(token, new PendingPresetDelete(userId, existing.name(), System.currentTimeMillis()));

        MessageEmbed embed = new EmbedBuilder()
                .setTitle("Delete preset \"" + existing.name() + "\"?")
                .setDescription("Are you sure? This action can't be undone.\n\n**Saved settings**\n"
                        + BotFormatter.summarizePresetSettings(existing.settings()))
                .setColor(new Color(0xDC3545))
                .build();
        ActionRow buttons = ActionRow.of(
                Button.secondary(PRESET_DELETE_CANCEL_PREFIX + token, "Cancel"),
                Button.danger(PRESET_DELETE_CONFIRM_PREFIX + token, "Delete")
        );
        event.getHook().sendMessageEmbeds(embed).setComponents(buttons).setEphemeral(true).queue();
    }

    private void handlePresetDeleteButton(ButtonInteractionEvent event, String componentId) {
        boolean confirm = componentId.startsWith(PRESET_DELETE_CONFIRM_PREFIX);
        String token = componentId.substring(confirm ? PRESET_DELETE_CONFIRM_PREFIX.length() : PRESET_DELETE_CANCEL_PREFIX.length());
        PendingPresetDelete pending = pendingPresetDeletes.get(token);
        if (pending == null || pending.isExpired()) {
            pendingPresetDeletes.remove(token);
            event.editMessage("This confirmation expired. Run `/preset delete` again.")
                    .setEmbeds().setComponents().queue();
            return;
        }
        if (event.getUser().getIdLong() != pending.ownerId()) {
            event.reply("This confirmation belongs to another user.").setEphemeral(true).queue();
            return;
        }
        pendingPresetDeletes.remove(token);
        if (!confirm) {
            event.editMessage("Canceled. Preset **" + BotFormatter.escapeMarkdown(pending.presetName()) + "** was kept.")
                    .setEmbeds().setComponents().queue();
            return;
        }
        runButtonAsync(event, "Preset deletion failed", "Something went wrong deleting that preset.", () -> {
            boolean deleted = backend.deletePreset(pending.ownerId(), pending.presetName());
            String msg = deleted
                    ? "Deleted preset **" + BotFormatter.escapeMarkdown(pending.presetName()) + "**."
                    : "Preset **" + BotFormatter.escapeMarkdown(pending.presetName()) + "** was already deleted.";
            event.editMessage(msg).setEmbeds().setComponents().queue();
        });
    }

    private record FilterArgs(
            String mods, Boolean exactMods, String hide, String status, Map<String, String> ranges
    ) {
        RecommendationSettings toSettings() {
            return BotOptions.buildSettings(null, mods, exactMods, hide, status, ranges);
        }

        RecommendationSettings applyTo(RecommendationSettings base) {
            return BotOptions.applyOverrides(base, mods, exactMods, hide, status, ranges);
        }
    }

    private static FilterArgs extractFilterArgs(SlashCommandInteractionEvent event) {
        return new FilterArgs(
                opt(event, "mods", OptionMapping::getAsString),
                opt(event, BotCommands.OPT_EXACT_MODS, OptionMapping::getAsBoolean),
                opt(event, "hide", OptionMapping::getAsString),
                opt(event, BotCommands.OPT_STATUS, OptionMapping::getAsString),
                extractRanges(event));
    }

    private PresetResponse requirePreset(long userId, String rawName) {
        String presetName = BotOptions.validatePresetName(rawName);
        return backend.getPreset(userId, presetName)
                .orElseThrow(() -> new BotOptions.OptionException(
                        "Preset `" + presetName + "` was not found. Use `/preset list` to see your saved presets."));
    }

    private void publishRecommendations(
            SlashCommandInteractionEvent event, long userId, long sessionPlayerId,
            RecommendationResponse result, String emptyMessage, Supplier<String> sessionLabelSupplier
    ) {
        lastRecommendationIds.put(userId, result.recommendationId());
        if (result.recommendations() == null || result.recommendations().isEmpty()) {
            event.getHook().sendMessage(emptyMessage).queue();
            return;
        }
        PaginationSession session = new PaginationSession(userId, sessionPlayerId, sessionLabelSupplier.get(), result);
        activeViews.put(result.recommendationId(), session);
        PaginationSession.RenderedPage firstPage = session.initialPage(backend);
        event.getHook().sendMessageEmbeds(firstPage.embed()).setComponents(firstPage.buttons()).queue();
    }

    private static void runButtonAsync(
            ButtonInteractionEvent event, String failureLog, String fallbackError, Runnable action
    ) {
        Thread.ofVirtual().start(() -> {
            try {
                action.run();
            } catch (BackendClient.BackendException e) {
                event.reply(e.getMessage()).setEphemeral(true).queue();
            } catch (Exception e) {
                log.error(failureLog, e);
                event.reply(fallbackError).setEphemeral(true).queue();
            }
        });
    }

    private static Map<String, String> extractRanges(SlashCommandInteractionEvent event) {
        Map<String, String> ranges = new LinkedHashMap<>();
        for (String name : BotOptions.RANGE_FILTER_NAMES) {
            String value = opt(event, name, OptionMapping::getAsString);
            if (value != null) {
                ranges.put(name, value);
            }
        }
        return ranges;
    }

    private record PendingPlayerTarget(String userArg, Optional<BotPlayerResponse> linked) {
        BotPlayerResponse resolve(BackendClient backend) {
            return userArg == null ? linked.orElseThrow() : backend.getPlayer(userArg);
        }

        boolean isOwnAccount(BotPlayerResponse target) {
            return linked.isPresent() && linked.get().playerId() == target.playerId();
        }
    }

    private PendingPlayerTarget prepareTargetPlayer(SlashCommandInteractionEvent event, long userId) {
        String userArg = opt(event, "user", OptionMapping::getAsString);
        Optional<BotPlayerResponse> linked = backend.getLink(userId);
        if (userArg == null && linked.isEmpty()) {
            throw new BotOptions.OptionException("Link your osu! account with `/link`, or pass `user`.");
        }
        return new PendingPlayerTarget(userArg, linked);
    }

    private void handleProfile(SlashCommandInteractionEvent event) {
        long userId = event.getUser().getIdLong();
        PendingPlayerTarget pendingTarget = prepareTargetPlayer(event, userId);
        event.deferReply().complete();
        BotPlayerResponse target = pendingTarget.resolve(backend);
        PlayerProfile profile = backend.getPlayerProfile(target.playerId());
        if (profile.scoreCount() == 0) {
            event.getHook().sendMessage("Not enough osu!standard plays found for **"
                    + BotFormatter.escapeMarkdown(target.username()) + "**.").queue();
            return;
        }
        EmbedBuilder embed = new EmbedBuilder()
                .setAuthor(target.username() + "'s Recommender Profile", OSU_USER_URL + target.playerId(), OSU_AVATAR_URL + target.playerId())
                .setColor(EMBED_COLOR)
                .addField("Comfort Zone", BotFormatter.formatProfileComfortZone(profile), false)
                .addField("Top Mods", BotFormatter.formatProfileMods(profile.modPreferences()), false)
                .setFooter("Based on " + profile.scoreCount() + " stored plays · " + SITE_HOST);
        if (profile.skillPreferences() != null && !profile.skillPreferences().isEmpty()) {
            BotFormatter.FormattedPredictions skills = BotFormatter.formatPredictions(profile.skillPreferences());
            embed.addField("Skill Focus (" + skills.bestSkill() + ")", skills.lines(), false);
        }
        event.getHook().sendMessageEmbeds(embed.build()).queue();
    }

    private void handleLink(SlashCommandInteractionEvent event) {
        String username = opt(event, "username", OptionMapping::getAsString);
        event.deferReply(true).complete();
        BotPlayerResponse player = backend.getPlayer(username);
        backend.setLink(event.getUser().getIdLong(), player.playerId(), player.username());
        event.getHook().sendMessage("Linked to **" + BotFormatter.escapeMarkdown(player.username())
                + "** (<" + OSU_USER_URL + player.playerId() + ">). `/rec` now uses this account.")
                .setEphemeral(true).queue();
    }

    private void handleUnlink(SlashCommandInteractionEvent event) {
        long userId = event.getUser().getIdLong();
        lastRecommendationIds.remove(userId);
        String msg = backend.deleteLink(userId)
                ? "Unlinked. The bot no longer stores your Discord ID or osu! account."
                : "You had no linked account. Your last `/rec` is forgotten.";
        event.reply(msg).setEphemeral(true).queue();
    }

    private record BeatmapOption(String beatmapId, Integer indexArg, String lastRecId) {}
    private record ResolvedSeed(String beatmapId, String seedMods) {}

    private BeatmapOption parseBeatmapOption(SlashCommandInteractionEvent event, long userId) {
        String beatmapArg = opt(event, BotCommands.OPT_BEATMAP, OptionMapping::getAsString);
        Integer indexArg = opt(event, BotCommands.OPT_INDEX, OptionMapping::getAsInt);
        if ((beatmapArg != null) == (indexArg != null)) {
            throw new BotOptions.OptionException("Give either `beatmap` or `index`.");
        }
        String beatmapId = beatmapArg != null ? BotOptions.parseBeatmapId(beatmapArg) : null;
        String lastRecId = indexArg != null ? lastRecommendationIds.get(userId) : null;
        if (indexArg != null && lastRecId == null) {
            throw new BotOptions.OptionException("Run `/rec` first, then pick a map from it with `index`.");
        }
        return new BeatmapOption(beatmapId, indexArg, lastRecId);
    }

    private ResolvedSeed resolveBeatmapOption(BeatmapOption option, long userId) {
        if (option.indexArg() == null) {
            return new ResolvedSeed(option.beatmapId(), null);
        }
        RecommendationPageResponse page = backend.recommendationPage(option.lastRecId(), userId, option.indexArg() - 1, 1);
        if (page.recommendations() == null || page.recommendations().isEmpty()) {
            throw new BotOptions.OptionException(String.format(Locale.US, "Your last `/rec` has maps 1 to %,d.", page.totalCount()));
        }
        Recommendation picked = page.recommendations().getFirst();
        return new ResolvedSeed(picked.beatmapId(), picked.mods());
    }

    private void handleClassify(SlashCommandInteractionEvent event) {
        long userId = event.getUser().getIdLong();
        BeatmapOption option = parseBeatmapOption(event, userId);
        event.deferReply(true).complete();

        ResolvedSeed seed = resolveBeatmapOption(option, userId);
        BotClassifyResponse res = backend.classify(seed.beatmapId());
        BotFormatter.FormattedPredictions formatted = BotFormatter.formatPredictions(res.predictions());
        MessageEmbed embed = new EmbedBuilder()
                .setTitle(BotFormatter.formatBeatmapTitle(res), BotFormatter.beatmapUrl(res.beatmapId()))
                .setDescription("Mostly **" + formatted.bestSkill() + "**\n\n" + formatted.lines())
                .setColor(EMBED_COLOR)
                .setFooter(String.format(Locale.US,
                        "★%.2f NM · mapped by %s · classifier trained on the NoMod slots (NM1-NM5) of tournament mappools",
                        res.starRating(), res.creator()))
                .build();
        event.getHook().sendMessageEmbeds(embed).setEphemeral(true).queue();
    }

    private static String resolveSimilarLabel(RecommendationResponse result, String beatmapId) {
        Recommendation first = result.recommendations().getFirst();
        if (first.matchedBeatmapTitle() != null && !first.matchedBeatmapTitle().isBlank()) {
            return first.matchedBeatmapArtist() + " - " + first.matchedBeatmapTitle();
        }
        return "beatmap #" + beatmapId;
    }

    private void handleSimilar(SlashCommandInteractionEvent event) {
        long userId = event.getUser().getIdLong();
        BeatmapOption option = parseBeatmapOption(event, userId);

        Map<String, String> ranges = new LinkedHashMap<>();
        String starsArg = opt(event, BotCommands.OPT_STARS, OptionMapping::getAsString);
        if (starsArg != null) {
            ranges.put(BotCommands.OPT_STARS, starsArg);
        }
        RecommendationSettings settings = BotOptions.buildSettings(
                null, opt(event, "mods", OptionMapping::getAsString), null, "none", null, ranges);

        event.deferReply().complete();

        ResolvedSeed seed = resolveBeatmapOption(option, userId);
        Optional<BotPlayerResponse> linked = backend.getLink(userId);
        linked.ifPresent(p -> {
            settings.playerId = p.playerId();
            settings.excludeAlreadyPlayed = true;
        });
        settings.seedBeatmapId = seed.beatmapId();
        if (seed.seedMods() != null && !seed.seedMods().isBlank()) {
            settings.seedMods = seed.seedMods();
        }

        RecommendationResponse result = backend.recommend(settings, userId, linked.isPresent());
        long sessionPlayerId = settings.playerId != null ? settings.playerId : 0L;
        publishRecommendations(
                event, userId, sessionPlayerId, result,
                "No similar maps matched those filters for beatmap `" + seed.beatmapId() + "`.",
                () -> "similar to " + resolveSimilarLabel(result, seed.beatmapId()));
    }

    private void handleChangelog(SlashCommandInteractionEvent event) {
        event.deferReply(true).complete();
        BotChangelog.ChangelogParts parts = BotChangelog.changelogParts(backend.changelog());
        List<MessageEmbed> embeds = parts.embeds().stream()
                .map(p -> new EmbedBuilder().setTitle(p.title()).setDescription(p.description()).setColor(EMBED_COLOR).build())
                .toList();
        event.getHook().sendMessage(parts.message()).addEmbeds(embeds).setEphemeral(true).queue();
    }

    private void handleHelp(SlashCommandInteractionEvent event) {
        BotHelp.HelpParts parts = BotHelp.helpEmbedParts();
        EmbedBuilder embed = new EmbedBuilder()
                .setTitle(parts.title()).setDescription(parts.description()).setColor(EMBED_COLOR);
        parts.fields().forEach(f -> embed.addField(f.name(), f.value(), false));
        event.replyEmbeds(embed.build()).setEphemeral(true).queue();
    }

    private static void replyError(SlashCommandInteractionEvent event, String message) {
        if (event.isAcknowledged()) {
            event.getHook().sendMessage(message).setEphemeral(true).queue();
        } else {
            event.reply(message).setEphemeral(true).queue();
        }
    }

    private static <T> T opt(SlashCommandInteractionEvent event, String name, Function<OptionMapping, T> getter) {
        OptionMapping m = event.getOption(name);
        return m == null ? null : getter.apply(m);
    }

    private record PendingPresetDelete(long ownerId, String presetName, long createdAtMs) {
        boolean isExpired() {
            return System.currentTimeMillis() - createdAtMs > VIEW_TIMEOUT_MS;
        }
    }

    /**
     * Connects to Discord with zero gateway intents, syncs slash commands (to {@code BOT_DEV_GUILD_ID} if set,
     * otherwise globally), and starts the 5-minute janitor that prunes expired pagination views.
     *
     * @throws Exception if required environment variables are missing or JDA startup fails
     */
    @SuppressWarnings("resource") // Daemon janitor runs for the lifetime of the bot process.
    static void main() throws Exception {
        String token = requireEnv("DISCORD_TOKEN");
        String apiKey = requireEnv("BOT_API_KEY");
        String backendUrl = System.getenv().getOrDefault("BOT_BACKEND_URL", "http://backend:8000");
        String devGuildId = System.getenv("BOT_DEV_GUILD_ID");

        RecommendOsuBot bot = new RecommendOsuBot(new BackendClient(backendUrl, apiKey));
        JDA jda = JDABuilder.createLight(token, Collections.emptyList()).addEventListeners(bot).build().awaitReady();
        syncCommands(jda, devGuildId);

        Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "view-janitor");
            t.setDaemon(true);
            return t;
        }).scheduleAtFixedRate(() -> {
            bot.activeViews.entrySet().removeIf(e -> e.getValue().isExpired());
            bot.pendingPresetDeletes.entrySet().removeIf(e -> e.getValue().isExpired());
            long now = System.currentTimeMillis();
            bot.recCooldownUntilMs.entrySet().removeIf(e -> e.getValue() <= now);
        }, 5, 5, TimeUnit.MINUTES);
        log.info("Logged in as {} ({})", jda.getSelfUser().getAsTag(), jda.getSelfUser().getId());
    }

    private static void syncCommands(JDA jda, String devGuildId) {
        List<CommandData> commands = buildCommands();
        if (devGuildId != null && !devGuildId.isBlank()) {
            Guild guild = jda.getGuildById(devGuildId.trim());
            if (guild != null) {
                guild.updateCommands().addCommands(commands).queue(
                        synced -> log.info("Synced {} slash commands to dev guild {}", synced.size(), devGuildId.trim()),
                        err -> log.error("Failed to sync slash commands to dev guild {}", devGuildId.trim(), err));
                // Clear any stale global commands on the dev bot so they don't duplicate guild commands.
                jda.updateCommands().queue(
                        _ -> {},
                        err -> log.warn("Failed to clear global commands on dev bot", err));
                return;
            }
            log.warn("BOT_DEV_GUILD_ID={} not found; falling back to global sync.", devGuildId);
        }
        jda.updateCommands().addCommands(commands).queue(
                synced -> log.info("Synced {} slash commands globally.", synced.size()),
                err -> log.error("Failed to sync slash commands globally.", err));
    }

    private static String requireEnv(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required environment variable: " + key);
        }
        return value;
    }
}
