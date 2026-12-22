package com.recommendosu.bot;

import com.recommendosu.shared.dto.BotClassifyResponse;
import com.recommendosu.shared.dto.BotPlayerResponse;
import com.recommendosu.shared.dto.BotPresetRequest;
import com.recommendosu.shared.dto.BotPresetResponse;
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
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.jetbrains.annotations.NotNull;

import java.awt.Color;
import java.util.ArrayList;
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
    private static final String OSU_USER_URL = "https://osu.ppy.sh/users/";
    private static final String OSU_AVATAR_URL = "https://a.ppy.sh/";
    private static final String PRESET_DELETE_CONFIRM_PREFIX = "presetdel:confirm:";
    private static final String PRESET_DELETE_CANCEL_PREFIX = "presetdel:cancel:";
    private static final String CMD_PRESET = "preset";
    private static final String SUBCMD_DELETE = "delete";
    private static final String OPT_EXACT_MODS = "exact_mods";
    private static final String OPT_STATUS = "status";
    private static final String OPT_BEATMAP = "beatmap";
    private static final String OPT_INDEX = "index";
    private static final String OPT_STARS = "stars";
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
        CommandData rec = Commands.slash("rec", "Recommend beatmaps. With no options, uses the website's default settings.")
                .addOption(OptionType.STRING, "user", "osu! username (defaults to the account you linked with /link)")
                .addOptions(new OptionData(OptionType.STRING, CMD_PRESET, "Saved filter preset from /preset save (other options override it)")
                        .setAutoComplete(true))
                .addOptions(buildFilterOptions());

        SubcommandData presetSave = new SubcommandData("save", "Save or update a named filter preset")
                .addOptions(new OptionData(OptionType.STRING, "name", "Preset name (up to " + BotPresetRequest.MAX_NAME_LENGTH + " characters)", true)
                        .setMaxLength(BotPresetRequest.MAX_NAME_LENGTH))
                .addOptions(buildFilterOptions());
        SubcommandData presetList = new SubcommandData("list", "List your saved filter presets");
        SubcommandData presetDelete = new SubcommandData(SUBCMD_DELETE, "Delete a saved filter preset")
                .addOptions(new OptionData(OptionType.STRING, "name", "Preset name to delete", true)
                        .setAutoComplete(true));
        CommandData preset = Commands.slash(CMD_PRESET, "Save, list, or delete named /rec filter presets")
                .addSubcommands(presetSave, presetList, presetDelete);

        return List.of(
                rec,
                preset,
                Commands.slash("link", "Link your osu! account, so /rec uses it by default")
                        .addOption(OptionType.STRING, "username", "Your osu! username", true),
                Commands.slash("unlink", "Remove your linked osu! account and forget your last /rec"),
                Commands.slash("classify", "What a beatmap mostly tests: aim, streams, alt, tech, or speed & stamina")
                        .addOption(OptionType.STRING, OPT_BEATMAP, "Beatmap link or ID, e.g. https://osu.ppy.sh/b/129891")
                        .addOptions(new OptionData(OptionType.INTEGER, OPT_INDEX, "A map from your last /rec, by its number in the list").setMinValue(1)),
                Commands.slash("profile", "Show your inferred difficulty comfort zone, mod preferences, and NM1-NM5 skill breakdown")
                        .addOption(OptionType.STRING, "user", "osu! username (defaults to your linked account)"),
                Commands.slash("similar", "Find beatmaps similar to a specific beatmap")
                        .addOption(OptionType.STRING, OPT_BEATMAP, "Beatmap link or ID, e.g. https://osu.ppy.sh/b/129891")
                        .addOptions(new OptionData(OptionType.INTEGER, OPT_INDEX, "A map from your last /rec, by its number in the list").setMinValue(1))
                        .addOption(OptionType.STRING, "mods", "Optional mod filter, e.g. HD HR or =HDDT")
                        .addOption(OptionType.STRING, OPT_STARS, "Optional star rating range, e.g. 5.5-6.5"),
                Commands.slash("changelog", "What's new on recommendosu.com and in the bot"),
                Commands.slash("help", "What /rec can do, with examples"));
    }

    private static List<OptionData> buildFilterOptions() {
        OptionData hideOpt = new OptionData(OptionType.STRING, "hide", "Maps to leave out (default: already played)");
        BotOptions.HIDE_CHOICES.forEach(hideOpt::addChoice);
        OptionData statusOpt = new OptionData(OptionType.STRING, OPT_STATUS, "Ranked, loved, or both (default: both)");
        BotOptions.STATUS_CHOICES.forEach(statusOpt::addChoice);
        return List.of(
                new OptionData(OptionType.STRING, "mods", "e.g. HD HR. -FL excludes, ~EZ allows EZ/HT/FL (off by default), =HDDT is that exact combination"),
                new OptionData(OptionType.BOOLEAN, OPT_EXACT_MODS, "Only the exact combination in mods, e.g. mods: HDDT gives HDDT but not HD or DT"),
                hideOpt,
                statusOpt,
                new OptionData(OptionType.STRING, "year", "Year ranked, e.g. 2015, 2015-2020 or 2020+"),
                new OptionData(OptionType.STRING, OPT_STARS, "Star rating range, e.g. 5.5-6.5, 6+ or <7"),
                new OptionData(OptionType.STRING, "bpm", "BPM range, e.g. 180-220, 200+ or <240"),
                new OptionData(OptionType.STRING, "pp", "SS pp range, e.g. 300-400, 300+ or <450"),
                new OptionData(OptionType.STRING, "cs", "Circle size range, e.g. 4-5 or <4.5"),
                new OptionData(OptionType.STRING, "ar", "Approach rate range, e.g. 9-10 or 9.5+"),
                new OptionData(OptionType.STRING, "od", "Overall difficulty range, e.g. 8-10 or 9+"),
                new OptionData(OptionType.STRING, "length", "Length in seconds or m:ss, e.g. 1:30-3:00 or <120"),
                new OptionData(OptionType.STRING, "combo", "Max combo range, e.g. 500-1500 or <1000")
        );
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
                    case CMD_PRESET -> handlePreset(event);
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
        boolean isRecPreset = "rec".equals(event.getName()) && CMD_PRESET.equals(event.getFocusedOption().getName());
        boolean isDeletePreset = CMD_PRESET.equals(event.getName())
                && SUBCMD_DELETE.equals(event.getSubcommandName())
                && "name".equals(event.getFocusedOption().getName());
        if (!isRecPreset && !isDeletePreset) {
            return;
        }
        String query = event.getFocusedOption().getValue().trim().toLowerCase(Locale.ROOT);
        long userId = event.getUser().getIdLong();
        Thread.ofVirtual().start(() -> {
            try {
                List<Command.Choice> choices = backend.listPresets(userId).stream()
                        .map(BotPresetResponse::name)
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
        Optional<ParsedButtonAction> parsed = PaginationAction.parseCustomId(componentId);
        if (parsed.isEmpty()) {
            return;
        }
        String recId = parsed.get().recommendationId();
        PaginationAction action = parsed.get().action();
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
        Thread.ofVirtual().start(() -> {
            try {
                RenderedPage rendered = session.turnPage(backend, action);
                event.editMessageEmbeds(rendered.embed()).setComponents(rendered.buttons()).queue();
            } catch (BackendClient.BackendException e) {
                event.reply(e.getMessage()).setEphemeral(true).queue();
            } catch (Exception e) {
                log.error("Pagination failed", e);
                event.reply("Something went wrong turning the page.").setEphemeral(true).queue();
            }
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
        Map<String, String> ranges = extractRanges(event);
        String modsArg = opt(event, "mods", OptionMapping::getAsString);
        Boolean exactModsArg = opt(event, OPT_EXACT_MODS, OptionMapping::getAsBoolean);
        String hideArg = opt(event, "hide", OptionMapping::getAsString);
        String statusArg = opt(event, OPT_STATUS, OptionMapping::getAsString);
        String presetArg = opt(event, CMD_PRESET, OptionMapping::getAsString);

        RecommendationSettings settings;
        if (presetArg != null && !presetArg.isBlank()) {
            String presetName = BotOptions.validatePresetName(presetArg);
            BotPresetResponse preset = backend.getPreset(userId, presetName)
                    .orElseThrow(() -> new BotOptions.OptionException(
                            "Preset `" + presetName + "` was not found. Use `/preset list` to see your saved presets."));
            settings = BotOptions.applyOverrides(preset.settings(), modsArg, exactModsArg, hideArg, statusArg, ranges);
        } else {
            settings = BotOptions.buildSettings(null, modsArg, exactModsArg, hideArg, statusArg, ranges);
        }

        String userArg = opt(event, "user", OptionMapping::getAsString);
        Optional<BotPlayerResponse> linked = backend.getLink(userId);
        if (userArg == null && linked.isEmpty()) {
            throw new BotOptions.OptionException("Link your osu! account with `/link`, or pass `user`.");
        }

        recCooldownUntilMs.put(userId, now + REC_COOLDOWN_MS);
        event.deferReply().complete();

        BotPlayerResponse target = userArg == null ? linked.orElseThrow() : backend.getPlayer(userArg);
        settings.playerId = target.playerId();
        boolean ownAccount = linked.isPresent() && linked.get().playerId() == target.playerId();

        RecommendationResponse result = backend.recommend(settings, userId, ownAccount);
        lastRecommendationIds.put(userId, result.recommendationId());
        if (result.recommendations() == null || result.recommendations().isEmpty()) {
            event.getHook().sendMessage("No maps matched those options for **"
                    + BotOptions.escapeMarkdown(target.username()) + "**. Try loosening the filters.").queue();
            return;
        }

        PaginationSession session = new PaginationSession(userId, target.playerId(), target.username(), result);
        activeViews.put(result.recommendationId(), session);
        RenderedPage firstPage = session.initialPage(backend);
        event.getHook().sendMessageEmbeds(firstPage.embed()).setComponents(firstPage.buttons()).queue();
    }

    private void handlePreset(SlashCommandInteractionEvent event) {
        String subcommand = event.getSubcommandName();
        if (subcommand == null) {
            throw new BotOptions.OptionException("Choose a subcommand: `/preset save`, `/preset list`, or `/preset delete`.");
        }
        switch (subcommand) {
            case "save" -> handlePresetSave(event);
            case "list" -> handlePresetList(event);
            case SUBCMD_DELETE -> handlePresetDelete(event);
            default -> throw new BotOptions.OptionException("Unknown preset subcommand.");
        }
    }

    private void handlePresetSave(SlashCommandInteractionEvent event) {
        String name = BotOptions.validatePresetName(opt(event, "name", OptionMapping::getAsString));
        RecommendationSettings settings = BotOptions.buildSettings(
                null,
                opt(event, "mods", OptionMapping::getAsString),
                opt(event, OPT_EXACT_MODS, OptionMapping::getAsBoolean),
                opt(event, "hide", OptionMapping::getAsString),
                opt(event, OPT_STATUS, OptionMapping::getAsString),
                extractRanges(event));

        event.deferReply(true).complete();
        BotPresetResponse saved = backend.savePreset(event.getUser().getIdLong(), name, settings);
        String summary = BotOptions.summarizePresetSettings(saved.settings());
        MessageEmbed embed = new EmbedBuilder()
                .setTitle("Saved preset: " + saved.name())
                .setDescription(summary + "\n\nUse it with `/rec preset: " + saved.name() + "`.")
                .setColor(EMBED_COLOR)
                .build();
        event.getHook().sendMessageEmbeds(embed).setEphemeral(true).queue();
    }

    private void handlePresetList(SlashCommandInteractionEvent event) {
        event.deferReply(true).complete();
        List<BotPresetResponse> presets = backend.listPresets(event.getUser().getIdLong());
        if (presets.isEmpty()) {
            event.getHook().sendMessage(
                    "You don't have any saved presets yet. Create one with `/preset save name: DT Farm mods: DT status: Ranked`.")
                    .setEphemeral(true).queue();
            return;
        }
        StringBuilder desc = new StringBuilder();
        for (BotPresetResponse preset : presets) {
            String line = "**" + BotOptions.escapeMarkdown(preset.name()) + "** — "
                    + BotOptions.summarizePresetSettings(preset.settings()) + "\n";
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

        BotPresetResponse existing = backend.getPreset(userId, name)
                .orElseThrow(() -> new BotOptions.OptionException(
                        "Preset `" + name + "` was not found. Use `/preset list` to see your saved presets."));

        String token = UUID.randomUUID().toString().replace("-", "");
        pendingPresetDeletes.put(token, new PendingPresetDelete(userId, existing.name(), System.currentTimeMillis()));

        MessageEmbed embed = new EmbedBuilder()
                .setTitle("Delete preset \"" + existing.name() + "\"?")
                .setDescription("Are you sure? This action can't be undone.\n\n**Saved settings**\n"
                        + BotOptions.summarizePresetSettings(existing.settings()))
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
            event.editMessage("Canceled. Preset **" + BotOptions.escapeMarkdown(pending.presetName()) + "** was kept.")
                    .setEmbeds().setComponents().queue();
            return;
        }
        Thread.ofVirtual().start(() -> {
            try {
                boolean deleted = backend.deletePreset(pending.ownerId(), pending.presetName());
                String msg = deleted
                        ? "Deleted preset **" + BotOptions.escapeMarkdown(pending.presetName()) + "**."
                        : "Preset **" + BotOptions.escapeMarkdown(pending.presetName()) + "** was already deleted.";
                event.editMessage(msg).setEmbeds().setComponents().queue();
            } catch (BackendClient.BackendException e) {
                event.reply(e.getMessage()).setEphemeral(true).queue();
            } catch (Exception e) {
                log.error("Preset deletion failed", e);
                event.reply("Something went wrong deleting that preset.").setEphemeral(true).queue();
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

    private void handleProfile(SlashCommandInteractionEvent event) {
        long userId = event.getUser().getIdLong();
        String userArg = opt(event, "user", OptionMapping::getAsString);
        Optional<BotPlayerResponse> linked = backend.getLink(userId);
        if (userArg == null && linked.isEmpty()) {
            throw new BotOptions.OptionException("Link your osu! account with `/link`, or pass `user`.");
        }
        event.deferReply().complete();
        BotPlayerResponse target = userArg == null ? linked.orElseThrow() : backend.getPlayer(userArg);
        PlayerProfile profile = backend.getPlayerProfile(target.playerId());
        if (profile.scoreCount() == 0) {
            event.getHook().sendMessage("Not enough osu!standard plays found for **"
                    + BotOptions.escapeMarkdown(target.username()) + "**.").queue();
            return;
        }
        EmbedBuilder embed = new EmbedBuilder()
                .setAuthor(target.username() + "'s Recommender Profile", OSU_USER_URL + target.playerId(), OSU_AVATAR_URL + target.playerId())
                .setColor(EMBED_COLOR)
                .addField("Comfort Zone", BotOptions.formatProfileComfortZone(profile), false)
                .addField("Top Mods", BotOptions.formatProfileMods(profile.modPreferences()), false)
                .setFooter("Based on " + profile.scoreCount() + " stored plays · " + SITE_HOST);
        if (profile.skillPreferences() != null && !profile.skillPreferences().isEmpty()) {
            BotOptions.FormattedPredictions skills = BotOptions.formatPredictions(profile.skillPreferences());
            embed.addField("Skill Focus (" + skills.bestSkill() + ")", skills.lines(), false);
        }
        event.getHook().sendMessageEmbeds(embed.build()).queue();
    }

    private void handleLink(SlashCommandInteractionEvent event) {
        String username = opt(event, "username", OptionMapping::getAsString);
        event.deferReply(true).complete();
        BotPlayerResponse player = backend.getPlayer(username);
        backend.setLink(event.getUser().getIdLong(), player.playerId(), player.username());
        event.getHook().sendMessage("Linked to **" + BotOptions.escapeMarkdown(player.username())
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
        String beatmapArg = opt(event, OPT_BEATMAP, OptionMapping::getAsString);
        Integer indexArg = opt(event, OPT_INDEX, OptionMapping::getAsInt);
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
        BotOptions.FormattedPredictions formatted = BotOptions.formatPredictions(res.predictions());
        MessageEmbed embed = new EmbedBuilder()
                .setTitle(BotOptions.formatBeatmapTitle(res), BotOptions.beatmapUrl(res.beatmapId()))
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
        String starsArg = opt(event, OPT_STARS, OptionMapping::getAsString);
        if (starsArg != null) {
            ranges.put(OPT_STARS, starsArg);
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
        lastRecommendationIds.put(userId, result.recommendationId());
        if (result.recommendations() == null || result.recommendations().isEmpty()) {
            event.getHook().sendMessage("No similar maps matched those filters for beatmap `" + seed.beatmapId() + "`.").queue();
            return;
        }

        String label = resolveSimilarLabel(result, seed.beatmapId());
        long sessionPlayerId = settings.playerId != null ? settings.playerId : 0L;
        PaginationSession session = new PaginationSession(userId, sessionPlayerId, "similar to " + label, result);
        activeViews.put(result.recommendationId(), session);
        RenderedPage firstPage = session.initialPage(backend);
        event.getHook().sendMessageEmbeds(firstPage.embed()).setComponents(firstPage.buttons()).queue();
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

    // ── Pagination actions & session state machine ─────────────────────────────

    private record ParsedButtonAction(String recommendationId, PaginationAction action) {}
    private record RenderedPage(MessageEmbed embed, ActionRow buttons) {}
    private record PendingPresetDelete(long ownerId, String presetName, long createdAtMs) {
        boolean isExpired() {
            return System.currentTimeMillis() - createdAtMs > VIEW_TIMEOUT_MS;
        }
    }

    private enum PaginationAction {
        BACK_10("back10", "« 10", -10, true),
        PREV("prev", "Previous", -1, true),
        NEXT("next", "Next", 1, false),
        FWD_10("fwd10", "10 »", 10, false);

        final String idSuffix;
        final String label;
        final int pageDelta;
        final boolean backward;

        PaginationAction(String idSuffix, String label, int pageDelta, boolean backward) {
            this.idSuffix = idSuffix;
            this.label = label;
            this.pageDelta = pageDelta;
            this.backward = backward;
        }

        String customId(String recId) {
            return "rec:" + recId + ":" + idSuffix;
        }

        static Optional<ParsedButtonAction> parseCustomId(String id) {
            if (id == null || !id.startsWith("rec:")) {
                return Optional.empty();
            }
            String[] parts = id.split(":");
            if (parts.length != 3) {
                return Optional.empty();
            }
            for (PaginationAction action : values()) {
                if (action.idSuffix.equals(parts[2])) {
                    return Optional.of(new ParsedButtonAction(parts[1], action));
                }
            }
            return Optional.empty();
        }
    }

    /** Thread-safe pagination state for one {@code /rec} message: all transitions run atomically under one lock. */
    private static final class PaginationSession {
        final long ownerId;
        private final long playerId;
        private final String username;
        private final String recommendationId;
        private final int totalCount;
        private final int pageCount;
        private int page = 0;
        private int chunkOffset = 0;
        private List<Recommendation> chunkRows;
        private volatile long lastTouchedMs = System.currentTimeMillis();

        PaginationSession(long ownerId, long playerId, String username, RecommendationResponse result) {
            this.ownerId = ownerId;
            this.playerId = playerId;
            this.username = username;
            this.recommendationId = result.recommendationId();
            this.totalCount = result.totalCount();
            this.pageCount = Math.max(1, (int) Math.ceil((double) totalCount / RECOMMENDATIONS_PER_PAGE));
            this.chunkRows = result.recommendations() == null ? List.of() : result.recommendations();
        }

        boolean isExpired() {
            return (System.currentTimeMillis() - lastTouchedMs) > VIEW_TIMEOUT_MS;
        }

        synchronized RenderedPage initialPage(BackendClient backend) {
            return renderPageAt(backend, 0);
        }

        synchronized RenderedPage turnPage(BackendClient backend, PaginationAction action) {
            return renderPageAt(backend, Math.clamp((long) page + action.pageDelta, 0, pageCount - 1));
        }

        private RenderedPage renderPageAt(BackendClient backend, int targetPage) {
            int start = targetPage * RECOMMENDATIONS_PER_PAGE;
            int end = Math.min(start + RECOMMENDATIONS_PER_PAGE, totalCount);
            // Fetch aligned 50-row chunks (10 pages) so stepping page-by-page hits the backend at most once every 10 clicks.
            if (!(chunkOffset <= start && end <= chunkOffset + chunkRows.size())) {
                int newChunkOffset = start - (start % RECOMMENDATION_CHUNK_SIZE);
                RecommendationPageResponse chunk = backend.recommendationPage(recommendationId, ownerId, newChunkOffset, RECOMMENDATION_CHUNK_SIZE);
                chunkOffset = newChunkOffset;
                chunkRows = chunk.recommendations() == null ? List.of() : chunk.recommendations();
            }
            int from = Math.max(0, start - chunkOffset);
            int to = Math.min(chunkRows.size(), end - chunkOffset);
            List<Recommendation> rows = from >= to ? List.of() : chunkRows.subList(from, to);
            page = targetPage;
            lastTouchedMs = System.currentTimeMillis();

            List<String> lines = new ArrayList<>(rows.size());
            for (int i = 0; i < rows.size(); i++) {
                lines.add(BotOptions.formatRecommendation(start + i + 1, rows.get(i)));
            }
            MessageEmbed embed = new EmbedBuilder()
                    .setAuthor("Recommendations for " + username, OSU_USER_URL + playerId, OSU_AVATAR_URL + playerId)
                    .setDescription(String.join("\n\n", lines))
                    .setColor(EMBED_COLOR)
                    .setFooter(String.format(Locale.US, "Page %,d/%,d · %,d matching maps · full list at %s",
                            page + 1, pageCount, totalCount, SITE_HOST))
                    .build();

            boolean atStart = page == 0;
            boolean atEnd = page >= pageCount - 1;
            List<Button> buttons = new ArrayList<>(PaginationAction.values().length);
            for (PaginationAction action : PaginationAction.values()) {
                buttons.add(Button.secondary(action.customId(recommendationId), action.label)
                        .withDisabled(action.backward ? atStart : atEnd));
            }
            return new RenderedPage(embed, ActionRow.of(buttons));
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
