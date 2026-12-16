package com.recommendosu.bot;

import com.recommendosu.shared.dto.BotClassifyResponse;
import com.recommendosu.shared.dto.BotPlayerResponse;
import com.recommendosu.shared.dto.Recommendation;
import com.recommendosu.shared.dto.RecommendationPageResponse;
import com.recommendosu.shared.dto.RecommendationResponse;
import com.recommendosu.shared.dto.RecommendationSettings;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Stateless JDA 6 Discord bot supporting {@code /rec}, {@code /link}, {@code /unlink},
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

    private final BackendClient backend;
    private final Map<Long, String> lastRecommendationIds = new ConcurrentHashMap<>();
    private final Map<Long, Long> recCooldownUntilMs = new ConcurrentHashMap<>();
    private final Map<String, PaginationSession> activeViews = new ConcurrentHashMap<>();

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
        OptionData hideOpt = new OptionData(OptionType.STRING, "hide", "Maps to leave out (default: already played)");
        BotOptions.HIDE_CHOICES.forEach(hideOpt::addChoice);
        OptionData statusOpt = new OptionData(OptionType.STRING, "status", "Ranked, loved, or both (default: both)");
        BotOptions.STATUS_CHOICES.forEach(statusOpt::addChoice);

        CommandData rec = Commands.slash("rec", "Recommend beatmaps. With no options, uses the website's default settings.")
                .addOption(OptionType.STRING, "user", "osu! username (defaults to the account you linked with /link)")
                .addOption(OptionType.STRING, "mods", "e.g. HD HR. -FL excludes, ~EZ allows EZ/HT/FL (off by default), =HDDT is that exact combination")
                .addOption(OptionType.BOOLEAN, "exact_mods", "Only the exact combination in mods, e.g. mods: HDDT gives HDDT but not HD or DT")
                .addOptions(hideOpt, statusOpt)
                .addOption(OptionType.STRING, "year", "Year ranked, e.g. 2015, 2015-2020 or 2020+")
                .addOption(OptionType.STRING, "stars", "Star rating range, e.g. 5.5-6.5, 6+ or <7")
                .addOption(OptionType.STRING, "bpm", "BPM range, e.g. 180-220, 200+ or <240")
                .addOption(OptionType.STRING, "pp", "SS pp range, e.g. 300-400, 300+ or <450")
                .addOption(OptionType.STRING, "cs", "Circle size range, e.g. 4-5 or <4.5")
                .addOption(OptionType.STRING, "ar", "Approach rate range, e.g. 9-10 or 9.5+")
                .addOption(OptionType.STRING, "od", "Overall difficulty range, e.g. 8-10 or 9+")
                .addOption(OptionType.STRING, "length", "Length in seconds or m:ss, e.g. 1:30-3:00 or <120")
                .addOption(OptionType.STRING, "combo", "Max combo range, e.g. 500-1500 or <1000");

        return List.of(
                rec,
                Commands.slash("link", "Link your osu! account, so /rec uses it by default")
                        .addOption(OptionType.STRING, "username", "Your osu! username", true),
                Commands.slash("unlink", "Remove your linked osu! account and forget your last /rec"),
                Commands.slash("classify", "What a beatmap mostly tests: aim, streams, alt, tech, or speed & stamina")
                        .addOption(OptionType.STRING, "beatmap", "Beatmap link or ID, e.g. https://osu.ppy.sh/b/129891")
                        .addOptions(new OptionData(OptionType.INTEGER, "index", "A map from your last /rec, by its number in the list").setMinValue(1)),
                Commands.slash("changelog", "What's new on recommendosu.com and in the bot"),
                Commands.slash("help", "What /rec can do, with examples"));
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
                    case "link" -> handleLink(event);
                    case "unlink" -> handleUnlink(event);
                    case "classify" -> handleClassify(event);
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
     * Handles {@code /rec} pagination button clicks, enforcing view expiry and command-owner isolation.
     *
     * @param event incoming JDA button interaction event
     */
    @Override
    public void onButtonInteraction(ButtonInteractionEvent event) {
        Optional<ParsedButtonAction> parsed = PaginationAction.parseCustomId(event.getComponentId());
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
        Map<String, String> ranges = new LinkedHashMap<>();
        for (String name : BotOptions.RANGE_FILTER_NAMES) {
            String value = opt(event, name, OptionMapping::getAsString);
            if (value != null) {
                ranges.put(name, value);
            }
        }
        RecommendationSettings settings = BotOptions.buildSettings(
                null,
                opt(event, "mods", OptionMapping::getAsString),
                opt(event, "exact_mods", OptionMapping::getAsBoolean),
                opt(event, "hide", OptionMapping::getAsString),
                opt(event, "status", OptionMapping::getAsString),
                ranges);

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

    private void handleClassify(SlashCommandInteractionEvent event) {
        String beatmapArg = opt(event, "beatmap", OptionMapping::getAsString);
        Integer indexArg = opt(event, "index", OptionMapping::getAsInt);
        if ((beatmapArg != null) == (indexArg != null)) {
            throw new BotOptions.OptionException("Give either `beatmap` or `index`.");
        }
        String beatmapId = null;
        String lastRecId = null;
        if (beatmapArg != null) {
            beatmapId = BotOptions.parseBeatmapId(beatmapArg);
        } else if ((lastRecId = lastRecommendationIds.get(event.getUser().getIdLong())) == null) {
            throw new BotOptions.OptionException("Run `/rec` first, then pick a map from it with `index`.");
        }
        event.deferReply(true).complete();

        if (indexArg != null) {
            RecommendationPageResponse page = backend.recommendationPage(lastRecId, event.getUser().getIdLong(), indexArg - 1, 1);
            if (page.recommendations() == null || page.recommendations().isEmpty()) {
                throw new BotOptions.OptionException(String.format(Locale.US, "Your last `/rec` has maps 1 to %,d.", page.totalCount()));
            }
            beatmapId = page.recommendations().getFirst().beatmapId();
        }
        BotClassifyResponse res = backend.classify(beatmapId);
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
                guild.updateCommands().addCommands(commands).queue();
                log.info("Synced {} slash commands to dev guild {}", commands.size(), devGuildId);
                return;
            }
            log.warn("BOT_DEV_GUILD_ID={} not found; falling back to global sync.", devGuildId);
        }
        jda.updateCommands().addCommands(commands).queue();
        log.info("Synced {} slash commands globally.", commands.size());
    }

    private static String requireEnv(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required environment variable: " + key);
        }
        return value;
    }
}
