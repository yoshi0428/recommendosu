package com.recommendosu.bot;

import com.recommendosu.shared.JsonSupport;
import com.recommendosu.shared.dto.BotClassifyResponse;
import com.recommendosu.shared.dto.BotPlayerResponse;
import com.recommendosu.shared.dto.BotPresetResponse;
import com.recommendosu.shared.dto.ChangelogEntry;
import com.recommendosu.shared.dto.PlayerProfile;
import com.recommendosu.shared.dto.Recommendation;
import com.recommendosu.shared.dto.RecommendationPageResponse;
import com.recommendosu.shared.dto.RecommendationResponse;
import com.recommendosu.shared.dto.RecommendationSettings;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.interactions.AutoCompleteQuery;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.CommandAutoCompleteInteraction;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.SlashCommandInteraction;
import net.dv8tion.jda.api.interactions.components.buttons.ButtonInteraction;
import net.dv8tion.jda.api.requests.restaction.CommandListUpdateAction;
import net.dv8tion.jda.api.requests.restaction.WebhookMessageCreateAction;
import net.dv8tion.jda.api.requests.restaction.interactions.AutoCompleteCallbackAction;
import net.dv8tion.jda.api.requests.restaction.interactions.MessageEditCallbackAction;
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction;
import net.dv8tion.jda.api.utils.data.DataObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class RecommendOsuBotTest {

    private HttpServer server;
    private RecommendOsuBot bot;

    private final Map<Long, BotPlayerResponse> links = new ConcurrentHashMap<>();
    private final Map<Long, Map<String, BotPresetResponse>> presets = new ConcurrentHashMap<>();
    private final AtomicReference<List<Recommendation>> recRows = new AtomicReference<>(List.of());
    private final AtomicInteger pageCalls = new AtomicInteger();
    private final AtomicBoolean failPage = new AtomicBoolean();
    private final AtomicBoolean failRecommend = new AtomicBoolean();
    private final AtomicBoolean failListPresets = new AtomicBoolean();
    private final AtomicBoolean failDeletePreset = new AtomicBoolean();
    private final AtomicBoolean emptyPage = new AtomicBoolean();

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);

        server.createContext("/api/v1/bot/players/", ex -> {
            String rest = ex.getRequestURI().getPath().substring("/api/v1/bot/players/".length());
            if (rest.endsWith("/profile")) {
                long pid = Long.parseLong(rest.substring(0, rest.length() - "/profile".length()));
                if (pid == 404L) {
                    respondJson(ex, 200, new PlayerProfile(pid, 0, null, null, null, null, null, null, null, null, null, null, Map.of(), Map.of()));
                } else {
                    respondJson(ex, 200, new PlayerProfile(
                            pid, 50, 6.2, 0.4, 9.4, 0.3, 8.7, 0.3, 195.0, 15.0, 320.0, 25.0,
                            Map.of("NM", 0.6, "HD", 0.4),
                            Map.of("NM1", 0.5, "NM2", 0.2, "NM3", 0.1, "NM4", 0.1, "NM5", 0.1)
                    ));
                }
                return;
            }
            if ("missing".equals(rest)) {
                respondJson(ex, 404, Map.of("detail", "Player missing not found."));
            } else {
                respondJson(ex, 200, new BotPlayerResponse(100L, rest));
            }
        });

        server.createContext("/api/v1/bot/links/", ex -> {
            long uid = Long.parseLong(ex.getRequestURI().getPath().substring("/api/v1/bot/links/".length()));
            switch (ex.getRequestMethod()) {
                case "GET" -> {
                    BotPlayerResponse p = links.get(uid);
                    if (p == null) respondJson(ex, 404, Map.of("detail", "No link"));
                    else respondJson(ex, 200, p);
                }
                case "PUT" -> {
                    String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    Map<?, ?> req = JsonSupport.MAPPER.readValue(body, Map.class);
                    BotPlayerResponse p = new BotPlayerResponse(((Number) req.get("player_id")).longValue(), (String) req.get("username"));
                    links.put(uid, p);
                    respondJson(ex, 200, p);
                }
                case "DELETE" -> {
                    boolean existed = links.remove(uid) != null;
                    respondJson(ex, 200, Map.of("deleted", existed));
                }
                default -> respondJson(ex, 405, Map.of());
            }
        });

        server.createContext("/api/v1/bot/recommend", ex -> {
            String path = ex.getRequestURI().getPath();
            if (path.endsWith("/page")) {
                pageCalls.incrementAndGet();
                if (failPage.get()) {
                    respondJson(ex, 404, Map.of("detail", "Recommendation cache expired."));
                    return;
                }
                String query = ex.getRequestURI().getQuery();
                int offset = 0;
                int limit = 50;
                for (String kv : query.split("&")) {
                    String[] p = kv.split("=");
                    if ("offset".equals(p[0])) offset = Integer.parseInt(p[1]);
                    if ("limit".equals(p[0])) limit = Integer.parseInt(p[1]);
                }
                List<Recommendation> all = recRows.get();
                if (emptyPage.get()) {
                    respondJson(ex, 200, new RecommendationPageResponse("rec-1", all.size(), offset, List.of(), null));
                    return;
                }
                int from = Math.min(offset, all.size());
                int to = Math.min(offset + limit, all.size());
                respondJson(ex, 200, new RecommendationPageResponse("rec-1", all.size(), offset, all.subList(from, to), null));
                return;
            }
            if (failRecommend.get()) {
                respondJson(ex, 400, Map.of("detail", "Backend rejected settings."));
                return;
            }
            List<Recommendation> all = recRows.get();
            List<Recommendation> firstChunk = all.subList(0, Math.min(50, all.size()));
            respondJson(ex, 200, new RecommendationResponse("rec-1", 100L, all.size(), 0, firstChunk));
        });

        server.createContext("/api/v1/bot/presets/", ex -> {
            String rest = ex.getRequestURI().getPath().substring("/api/v1/bot/presets/".length());
            int slash = rest.indexOf('/');
            long uid = Long.parseLong(slash < 0 ? rest : rest.substring(0, slash));
            String name = slash < 0 ? null : rest.substring(slash + 1);
            Map<String, BotPresetResponse> userPresets = presets.computeIfAbsent(uid, _ -> new LinkedHashMap<>());
            switch (ex.getRequestMethod()) {
                case "GET" -> {
                    if (name == null) {
                        if (failListPresets.get()) {
                            respondJson(ex, 500, Map.of("detail", "boom"));
                        } else {
                            respondJson(ex, 200, List.copyOf(userPresets.values()));
                        }
                    } else {
                        BotPresetResponse found = userPresets.get(name);
                        if (found == null) respondJson(ex, 404, Map.of("detail", "Not found"));
                        else respondJson(ex, 200, found);
                    }
                }
                case "PUT" -> {
                    String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    Map<?, ?> req = JsonSupport.MAPPER.readValue(body, Map.class);
                    String pName = (String) req.get("name");
                    RecommendationSettings settings = JsonSupport.MAPPER.convertValue(req.get("settings"), RecommendationSettings.class);
                    BotPresetResponse saved = new BotPresetResponse(pName, settings, "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z");
                    userPresets.put(pName, saved);
                    respondJson(ex, 200, saved);
                }
                case "DELETE" -> {
                    if (failDeletePreset.get()) {
                        respondJson(ex, 400, Map.of("detail", "Delete failed."));
                    } else {
                        boolean deleted = userPresets.remove(name) != null;
                        respondJson(ex, 200, Map.of("deleted", deleted));
                    }
                }
                default -> respondJson(ex, 405, Map.of());
            }
        });

        server.createContext("/api/v1/bot/classify/", ex -> {
            String bmId = ex.getRequestURI().getPath().substring("/api/v1/bot/classify/".length());
            BotClassifyResponse resp = new BotClassifyResponse(
                    bmId, "99", "Freedom Dive", "xi", "Mapper", "Four Dimensions", "ranked", 7.25,
                    Map.of("NM1", 0.1, "NM2", 0.7, "NM3", 0.1, "NM4", 0.05, "NM5", 0.05)
            );
            respondJson(ex, 200, resp);
        });

        server.createContext("/api/v1/changelog", ex ->
                respondJson(ex, 200, List.of(new ChangelogEntry("2026-11-01", "v1", List.of("Added bot tests")))));

        server.start();
        BackendClient client = new BackendClient("http://127.0.0.1:" + server.getAddress().getPort(), "test-key");
        bot = new RecommendOsuBot(client);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    // ── /rec and pagination ────────────────────────────────────────────────────

    @Test
    void recHappyPathPaginationAndChunkPrefetch() throws Exception {
        links.put(1L, new BotPlayerResponse(100L, "peppy"));
        recRows.set(sampleRecommendations(55));

        RecordedReply recReply = dispatchSlash(1L, "rec", null, Map.of());
        assertEquals(1, recReply.embeds.size());
        MessageEmbed page1 = recReply.embeds.getFirst();
        assertTrue(page1.getFooter().getText().startsWith("Page 1/11"));
        assertTrue(page1.getDescription().contains("**1.**"));
        assertTrue(page1.getDescription().contains("**5.**"));
        assertEquals(1, recReply.components.size());
        List<Button> buttons1 = recReply.components.getFirst().getButtons();
        assertTrue(buttons1.get(0).isDisabled());  // back10
        assertTrue(buttons1.get(1).isDisabled());  // prev
        assertFalse(buttons1.get(2).isDisabled()); // next
        assertFalse(buttons1.get(3).isDisabled()); // fwd10

        // Cooldown immediately blocks a second /rec by the same user
        RecordedReply cooldownReply = dispatchSlash(1L, "rec", null, Map.of());
        assertTrue(cooldownReply.ephemeral);
        assertTrue(cooldownReply.text.contains("Slow down"));

        // Stepping Next stays inside initial 50-row chunk (0 backend page calls)
        RecordedReply page2 = dispatchButton(1L, "rec:rec-1:next");
        assertEquals(0, pageCalls.get());
        assertTrue(page2.embeds.getFirst().getFooter().getText().startsWith("Page 2/11"));
        assertTrue(page2.embeds.getFirst().getDescription().contains("**6.**"));

        // Jumping forward 10 pages clamps to last page (page 11, index 10) and fetches second chunk
        RecordedReply page11 = dispatchButton(1L, "rec:rec-1:fwd10");
        assertEquals(1, pageCalls.get());
        assertTrue(page11.embeds.getFirst().getFooter().getText().startsWith("Page 11/11"));
        assertTrue(page11.embeds.getFirst().getDescription().contains("**51.**"));
        assertTrue(page11.components.getFirst().getButtons().get(2).isDisabled()); // next disabled at end
        assertTrue(page11.components.getFirst().getButtons().get(3).isDisabled()); // fwd10 disabled at end

        // Stepping prev and back10 returns to page 1 (fetches chunk 0 again)
        RecordedReply page10 = dispatchButton(1L, "rec:rec-1:prev");
        assertTrue(page10.embeds.getFirst().getFooter().getText().startsWith("Page 10/11"));
        RecordedReply backTo1 = dispatchButton(1L, "rec:rec-1:back10");
        assertTrue(backTo1.embeds.getFirst().getFooter().getText().startsWith("Page 1/11"));
    }

    @Test
    void recPaginationAuthErrorsAndSessionExpiry() throws Exception {
        links.put(1L, new BotPlayerResponse(100L, "peppy"));
        recRows.set(sampleRecommendations(55));
        dispatchSlash(1L, "rec", null, Map.of());

        // Another user cannot paginate someone else's view
        RecordedReply wrongUser = dispatchButton(2L, "rec:rec-1:next");
        assertTrue(wrongUser.ephemeral);
        assertTrue(wrongUser.text.contains("someone else's"));

        // Backend error during chunk fetch replies ephemerally
        failPage.set(true);
        RecordedReply errPage = dispatchButton(1L, "rec:rec-1:fwd10");
        assertTrue(errPage.ephemeral);
        assertTrue(errPage.text.contains("expired"));
        failPage.set(false);

        // Unknown / malformed customIds are ignored cleanly
        assertNoActionButton(1L, "unrelated:button");
        assertNoActionButton(1L, "rec:onlytwo");
        assertNoActionButton(1L, "rec:rec-1:invalidaction");

        // Unknown session replies expired
        RecordedReply missingSession = dispatchButton(1L, "rec:does-not-exist:next");
        assertTrue(missingSession.ephemeral);
        assertTrue(missingSession.text.contains("expired"));

        // Expire the session via reflection on lastTouchedMs and verify expiry path
        expireActiveView("rec-1");
        RecordedReply expiredSession = dispatchButton(1L, "rec:rec-1:next");
        assertTrue(expiredSession.ephemeral);
        assertTrue(expiredSession.text.contains("expired"));
    }

    @Test
    void recWithUserPresetEmptyAndErrorPaths() throws Exception {
        // No link and no user arg -> error before defer
        RecordedReply unlinked = dispatchSlash(10L, "rec", null, Map.of());
        assertTrue(unlinked.ephemeral);
        assertTrue(unlinked.text.contains("/link"));

        // Invalid range option -> error before defer
        RecordedReply badOpt = dispatchSlash(10L, "rec", null, Map.of("user", "peppy", "stars", "not-a-range"));
        assertTrue(badOpt.ephemeral);
        assertTrue(badOpt.text.contains("Can't read"));

        // Missing preset -> error before defer
        RecordedReply missingPreset = dispatchSlash(10L, "rec", null, Map.of("user", "peppy", "preset", "Nope"));
        assertTrue(missingPreset.ephemeral);
        assertTrue(missingPreset.text.contains("was not found"));

        // Valid preset + overrides + empty recommendation result
        RecommendationSettings presetSettings = BotOptions.buildSettings(null, "DT", false, "played", "ranked", Map.of());
        presets.computeIfAbsent(11L, _ -> new LinkedHashMap<>())
                .put("DTFarm", new BotPresetResponse("DTFarm", presetSettings, "2026-01-01", "2026-01-01"));
        recRows.set(List.of());
        RecordedReply emptyRes = dispatchSlash(11L, "rec", null, Map.of(
                "user", "peppy", "preset", "DTFarm", "stars", "6-7", "exact_mods", false));
        assertTrue(emptyRes.text.contains("No maps matched"));

        // Backend error after deferReply uses hook
        failRecommend.set(true);
        RecordedReply afterDeferErr = dispatchSlash(12L, "rec", null, Map.of("user", "peppy"));
        assertTrue(afterDeferErr.ephemeral);
        assertTrue(afterDeferErr.text.contains("Backend rejected settings."));
        failRecommend.set(false);
    }

    // ── /preset save, list, delete, confirmation buttons, autocomplete ─────────

    @Test
    void presetCrudListTruncationAndAutocomplete() throws Exception {
        // Missing / unknown subcommand
        assertTrue(dispatchSlash(20L, "preset", null, Map.of()).text.contains("Choose a subcommand"));
        assertTrue(dispatchSlash(20L, "preset", "bogus", Map.of()).text.contains("Unknown preset subcommand"));

        // Empty list
        RecordedReply emptyList = dispatchSlash(20L, "preset", "list", Map.of());
        assertTrue(emptyList.ephemeral);
        assertTrue(emptyList.text.contains("don't have any saved presets"));

        // Save preset
        RecordedReply saved = dispatchSlash(20L, "preset", "save", Map.of("name", "DTFarm", "mods", "DT", "status", "ranked"));
        assertTrue(saved.ephemeral);
        assertEquals("Saved preset: DTFarm", saved.embeds.getFirst().getTitle());

        // Non-empty list
        RecordedReply list = dispatchSlash(20L, "preset", "list", Map.of());
        assertEquals("Your saved presets (1)", list.embeds.getFirst().getTitle());
        assertTrue(list.embeds.getFirst().getDescription().contains("DTFarm"));

        // Autocomplete for /rec preset and /preset delete name
        List<Command.Choice> acAll = dispatchAutoComplete(20L, "rec", null, "preset", "");
        assertEquals(1, acAll.size());
        assertEquals("DTFarm", acAll.getFirst().getName());

        List<Command.Choice> acFiltered = dispatchAutoComplete(20L, "preset", "delete", "name", "dtf");
        assertEquals(1, acFiltered.size());

        List<Command.Choice> acNoMatch = dispatchAutoComplete(20L, "rec", null, "preset", "zzz");
        assertTrue(acNoMatch.isEmpty());

        // Autocomplete backend failure returns empty choices
        failListPresets.set(true);
        List<Command.Choice> acErr = dispatchAutoComplete(20L, "rec", null, "preset", "");
        assertTrue(acErr.isEmpty());
        failListPresets.set(false);

        // Unrelated autocomplete does nothing
        assertNoActionAutoComplete(20L, "help", null, "other", "");

        // List truncation over 3900 characters
        Map<String, BotPresetResponse> many = presets.computeIfAbsent(21L, _ -> new LinkedHashMap<>());
        RecommendationSettings bigSettings = BotOptions.buildSettings(
                null, "HDDT", false, "played_recent", "ranked",
                Map.of("year", "2015-2022", "stars", "5-7", "bpm", "180-220", "pp", "300-500", "length", "1:00-3:00"));
        for (int i = 0; i < 60; i++) {
            String n = "Preset_" + String.format("%02d", i) + "_LongName";
            many.put(n, new BotPresetResponse(n, bigSettings, "2026-01-01", "2026-01-01"));
        }
        RecordedReply truncated = dispatchSlash(21L, "preset", "list", Map.of());
        assertTrue(truncated.embeds.getFirst().getDescription().endsWith("…and more."));
    }

    @Test
    void presetDeleteConfirmationAndErrorPaths() throws Exception {
        dispatchSlash(20L, "preset", "save", Map.of("name", "DTFarm", "mods", "DT", "status", "ranked"));

        // Delete missing preset
        RecordedReply delMissing = dispatchSlash(20L, "preset", "delete", Map.of("name", "Ghost"));
        assertTrue(delMissing.text.contains("was not found"));

        // Delete existing preset -> cancel button
        RecordedReply delPrompt1 = dispatchSlash(20L, "preset", "delete", Map.of("name", "DTFarm"));
        assertEquals(2, delPrompt1.components.getFirst().getButtons().size());
        String cancelId = delPrompt1.components.getFirst().getButtons().get(0).getCustomId();
        String confirmId1 = delPrompt1.components.getFirst().getButtons().get(1).getCustomId();

        // Wrong user cannot click confirmation
        RecordedReply wrongUserDel = dispatchButton(99L, confirmId1);
        assertTrue(wrongUserDel.ephemeral);
        assertTrue(wrongUserDel.text.contains("another user"));

        // Cancel keeps preset
        RecordedReply canceled = dispatchButton(20L, cancelId);
        assertTrue(canceled.text.contains("Canceled"));
        assertTrue(presets.get(20L).containsKey("DTFarm"));

        // Clicking same token again reports expired
        RecordedReply reused = dispatchButton(20L, confirmId1);
        assertTrue(reused.text.contains("expired"));

        // Delete existing preset -> confirm button with backend error
        RecordedReply delPromptErr = dispatchSlash(20L, "preset", "delete", Map.of("name", "DTFarm"));
        String confirmIdErr = delPromptErr.components.getFirst().getButtons().get(1).getCustomId();
        failDeletePreset.set(true);
        RecordedReply delErrReply = dispatchButton(20L, confirmIdErr);
        assertTrue(delErrReply.ephemeral);
        assertTrue(delErrReply.text.contains("Delete failed."));
        failDeletePreset.set(false);

        // Delete existing preset -> confirm button succeeds
        RecordedReply delPrompt2 = dispatchSlash(20L, "preset", "delete", Map.of("name", "DTFarm"));
        String confirmId2 = delPrompt2.components.getFirst().getButtons().get(1).getCustomId();
        RecordedReply deleted = dispatchButton(20L, confirmId2);
        assertTrue(deleted.text.contains("Deleted preset"));

        // Confirm when already deleted on backend
        presets.get(20L).put("Temp", new BotPresetResponse("Temp", new RecommendationSettings(), "2026-01-01", "2026-01-01"));
        RecordedReply delPrompt3 = dispatchSlash(20L, "preset", "delete", Map.of("name", "Temp"));
        presets.get(20L).remove("Temp");
        String confirmId3 = delPrompt3.components.getFirst().getButtons().get(1).getCustomId();
        RecordedReply alreadyDeleted = dispatchButton(20L, confirmId3);
        assertTrue(alreadyDeleted.text.contains("already deleted"));
    }

    // ── /link, /unlink, /classify, /changelog, /help, unknown ──────────────────

    @Test
    void linkUnlinkClassifyChangelogHelpAndUnknownCommand() throws Exception {
        // /link
        RecordedReply linked = dispatchSlash(30L, "link", null, Map.of("username", "peppy"));
        assertTrue(linked.ephemeral);
        assertTrue(linked.text.contains("Linked to **peppy**"));

        // /unlink when linked
        RecordedReply unlinked1 = dispatchSlash(30L, "unlink", null, Map.of());
        assertTrue(unlinked1.text.contains("Unlinked."));

        // /unlink when not linked
        RecordedReply unlinked2 = dispatchSlash(30L, "unlink", null, Map.of());
        assertTrue(unlinked2.text.contains("no linked account"));

        // /classify validation errors
        assertTrue(dispatchSlash(30L, "classify", null, Map.of()).text.contains("Give either"));
        assertTrue(dispatchSlash(30L, "classify", null, Map.of("beatmap", "129891", "index", 1)).text.contains("Give either"));
        assertTrue(dispatchSlash(30L, "classify", null, Map.of("index", 1)).text.contains("Run `/rec` first"));

        // /classify by beatmap URL
        RecordedReply classifiedUrl = dispatchSlash(30L, "classify", null, Map.of("beatmap", "https://osu.ppy.sh/b/129891"));
        assertTrue(classifiedUrl.ephemeral);
        assertTrue(classifiedUrl.embeds.getFirst().getDescription().contains("Streams"));

        // /classify by index after running /rec
        recRows.set(sampleRecommendations(3));
        dispatchSlash(30L, "rec", null, Map.of("user", "peppy"));
        RecordedReply classifiedIdx = dispatchSlash(30L, "classify", null, Map.of("index", 2));
        assertEquals(1, classifiedIdx.embeds.size());

        // /classify by out-of-range index (backend returns empty page)
        emptyPage.set(true);
        RecordedReply outOfRange = dispatchSlash(30L, "classify", null, Map.of("index", 99));
        assertTrue(outOfRange.text.contains("Your last `/rec` has maps 1 to"));
        emptyPage.set(false);

        // /changelog
        RecordedReply changelog = dispatchSlash(30L, "changelog", null, Map.of());
        assertTrue(changelog.ephemeral);
        assertTrue(changelog.text.contains("latest changes"));
        assertEquals(1, changelog.embeds.size());

        // /help
        RecordedReply help = dispatchSlash(30L, "help", null, Map.of());
        assertTrue(help.ephemeral);
        assertEquals("How to use /rec", help.embeds.getFirst().getTitle());

        // Unknown command
        RecordedReply unknown = dispatchSlash(30L, "doesnotexist", null, Map.of());
        assertTrue(unknown.ephemeral);
        assertEquals("Unknown command.", unknown.text);
    }

    @Test
    void profileAndSimilarCommands() throws Exception {
        // /profile without link or user
        assertTrue(dispatchSlash(40L, "profile", null, Map.of()).text.contains("/link"));

        // /profile happy path
        links.put(40L, new BotPlayerResponse(100L, "peppy"));
        RecordedReply profileReply = dispatchSlash(40L, "profile", null, Map.of());
        assertEquals(1, profileReply.embeds.size());
        assertTrue(profileReply.embeds.getFirst().getAuthor().getName().contains("peppy"));

        // /profile with 0 plays
        links.put(41L, new BotPlayerResponse(404L, "newplayer"));
        RecordedReply emptyProfile = dispatchSlash(41L, "profile", null, Map.of());
        assertTrue(emptyProfile.text.contains("Not enough osu!standard plays"));

        // /similar validation errors
        assertTrue(dispatchSlash(40L, "similar", null, Map.of()).text.contains("Give either"));
        assertTrue(dispatchSlash(40L, "similar", null, Map.of("beatmap", "129891", "index", 1)).text.contains("Give either"));
        assertTrue(dispatchSlash(40L, "similar", null, Map.of("index", 1)).text.contains("Run `/rec` first"));

        // /similar by beatmap ID
        recRows.set(sampleRecommendations(3));
        RecordedReply simById = dispatchSlash(40L, "similar", null, Map.of("beatmap", "129891", "stars", "5-7"));
        assertEquals(1, simById.embeds.size());

        // /similar by index using previous recommendation
        RecordedReply simByIdx = dispatchSlash(40L, "similar", null, Map.of("index", 1));
        assertEquals(1, simByIdx.embeds.size());

        // /similar empty result
        recRows.set(List.of());
        RecordedReply simEmpty = dispatchSlash(40L, "similar", null, Map.of("beatmap", "129891"));
        assertTrue(simEmpty.text.contains("No similar maps matched"));
    }

    @Test
    void syncCommandsAndRequireEnvHelpers() throws Exception {
        Method syncCommands = RecommendOsuBot.class.getDeclaredMethod("syncCommands", JDA.class, String.class);
        syncCommands.setAccessible(true);

        AtomicInteger globalCalls = new AtomicInteger();
        AtomicInteger guildCalls = new AtomicInteger();

        CommandListUpdateAction guildAction = mockCommandListUpdateAction(guildCalls);
        CommandListUpdateAction globalAction = mockCommandListUpdateAction(globalCalls);
        Guild guild = (Guild) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[]{Guild.class},
                (_, method, _) -> "updateCommands".equals(method.getName()) ? guildAction : null);

        JDA jdaWithGuild = (JDA) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[]{JDA.class},
                (_, method, args) -> switch (method.getName()) {
                    case "getGuildById" -> "12345".equals(args[0]) ? guild : null;
                    case "updateCommands" -> globalAction;
                    default -> null;
                });

        // Dev guild found: updates guild commands AND clears global commands
        syncCommands.invoke(null, jdaWithGuild, "12345");
        assertEquals(1, guildCalls.get());
        assertEquals(1, globalCalls.get());

        // Dev guild not found: falls back to global sync
        syncCommands.invoke(null, jdaWithGuild, "99999");
        assertEquals(1, guildCalls.get());
        assertEquals(2, globalCalls.get());

        // No dev guild set: global sync
        syncCommands.invoke(null, jdaWithGuild, null);
        assertEquals(3, globalCalls.get());

        // requireEnv throws when missing
        Method requireEnv = RecommendOsuBot.class.getDeclaredMethod("requireEnv", String.class);
        requireEnv.setAccessible(true);
        InvocationTargetException ex = assertThrows(InvocationTargetException.class,
                () -> requireEnv.invoke(null, "RECOMMENDOSU_DEFINITELY_UNSET_ENV_VAR_XYZ"));
        assertInstanceOf(IllegalStateException.class, ex.getCause());
    }

    // ── JDA proxy harness ──────────────────────────────────────────────────────

    private static final class RecordedReply {
        String text = "";
        boolean ephemeral;
        final List<MessageEmbed> embeds = new ArrayList<>();
        final List<ActionRow> components = new ArrayList<>();
    }

    private RecordedReply dispatchSlash(long userId, String name, String subcommand, Map<String, Object> options) throws Exception {
        CompletableFuture<RecordedReply> future = new CompletableFuture<>();
        RecordedReply recorded = new RecordedReply();
        AtomicBoolean acknowledged = new AtomicBoolean();
        User user = mockUser(userId);
        InteractionHook hook = mockHook(recorded, future);

        List<OptionMapping> optionMappings = options.entrySet().stream()
                .map(e -> optionMapping(e.getKey(), e.getValue()))
                .toList();

        SlashCommandInteraction interaction = (SlashCommandInteraction) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[]{SlashCommandInteraction.class},
                (_, method, args) -> switch (method.getName()) {
                    case "getName" -> name;
                    case "getSubcommandName" -> subcommand;
                    case "getUser" -> user;
                    case "getOptions" -> optionMappings;
                    case "getOptionsByName" -> optionMappings.stream().filter(o -> o.getName().equals(args[0])).toList();
                    case "getOption" -> optionMappings.stream().filter(o -> o.getName().equals(args[0])).findFirst().orElse(null);
                    case "isAcknowledged" -> acknowledged.get();
                    case "deferReply" -> {
                        if (args != null && args.length == 1 && args[0] instanceof Boolean b) {
                            recorded.ephemeral = b;
                        }
                        yield mockReplyAction(recorded, future, hook, acknowledged);
                    }
                    case "reply" -> {
                        recorded.text = String.valueOf(args[0]);
                        yield mockReplyAction(recorded, future, hook, acknowledged);
                    }
                    case "replyEmbeds" -> {
                        collectEmbeds(args, recorded.embeds);
                        yield mockReplyAction(recorded, future, hook, acknowledged);
                    }
                    case "getHook" -> hook;
                    default -> defaultReturn(method.getReturnType());
                });

        SlashCommandInteractionEvent event = new SlashCommandInteractionEvent(null, 0L, interaction);
        bot.onSlashCommandInteraction(event);
        return future.get(5, TimeUnit.SECONDS);
    }

    private RecordedReply dispatchButton(long userId, String componentId) throws Exception {
        CompletableFuture<RecordedReply> future = new CompletableFuture<>();
        RecordedReply recorded = new RecordedReply();
        AtomicBoolean acknowledged = new AtomicBoolean();
        User user = mockUser(userId);

        ButtonInteraction interaction = (ButtonInteraction) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[]{ButtonInteraction.class},
                (_, method, args) -> switch (method.getName()) {
                    case "getComponentId" -> componentId;
                    case "getUser" -> user;
                    case "deferReply" -> mockReplyAction(recorded, future, null, acknowledged);
                    case "deferEdit" -> mockEditAction(recorded, future);
                    case "reply" -> {
                        recorded.text = String.valueOf(args[0]);
                        yield mockReplyAction(recorded, future, null, acknowledged);
                    }
                    case "editMessage" -> {
                        recorded.text = String.valueOf(args[0]);
                        yield mockEditAction(recorded, future);
                    }
                    case "editMessageEmbeds" -> {
                        collectEmbeds(args, recorded.embeds);
                        yield mockEditAction(recorded, future);
                    }
                    default -> defaultReturn(method.getReturnType());
                });

        ButtonInteractionEvent event = new ButtonInteractionEvent(null, 0L, interaction);
        bot.onButtonInteraction(event);
        return future.get(5, TimeUnit.SECONDS);
    }

    private void assertNoActionButton(long userId, String componentId) {
        AtomicBoolean called = new AtomicBoolean();
        User user = mockUser(userId);
        ButtonInteraction interaction = (ButtonInteraction) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[]{ButtonInteraction.class},
                (_, method, _) -> switch (method.getName()) {
                    case "getComponentId" -> componentId;
                    case "getUser" -> user;
                    case "deferReply", "deferEdit", "reply", "editMessage", "editMessageEmbeds" -> {
                        called.set(true);
                        yield null;
                    }
                    default -> defaultReturn(method.getReturnType());
                });
        bot.onButtonInteraction(new ButtonInteractionEvent(null, 0L, interaction));
        assertFalse(called.get());
    }

    @SuppressWarnings("unchecked")
    private List<Command.Choice> dispatchAutoComplete(long userId, String name, String subcommand, String focusedName, String focusedVal) throws Exception {
        CompletableFuture<List<Command.Choice>> future = new CompletableFuture<>();
        User user = mockUser(userId);
        AutoCompleteQuery query = new AutoCompleteQuery(optionMapping(focusedName, focusedVal));

        CommandAutoCompleteInteraction interaction = (CommandAutoCompleteInteraction) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[]{CommandAutoCompleteInteraction.class},
                (_, method, args) -> switch (method.getName()) {
                    case "getName" -> name;
                    case "getSubcommandName" -> subcommand;
                    case "getUser" -> user;
                    case "getFocusedOption" -> query;
                    case "replyChoices" -> {
                        Collection<Command.Choice> choices = (Collection<Command.Choice>) args[0];
                        yield Proxy.newProxyInstance(
                                getClass().getClassLoader(),
                                new Class<?>[]{AutoCompleteCallbackAction.class},
                                (_, m, _) -> {
                                    if ("queue".equals(m.getName())) future.complete(List.copyOf(choices));
                                    return null;
                                });
                    }
                    default -> defaultReturn(method.getReturnType());
                });

        bot.onCommandAutoCompleteInteraction(new CommandAutoCompleteInteractionEvent(null, 0L, interaction));
        return future.get(5, TimeUnit.SECONDS);
    }

    private void assertNoActionAutoComplete(long userId, String name, String subcommand, String focusedName, String focusedVal) {
        AtomicBoolean called = new AtomicBoolean();
        User user = mockUser(userId);
        AutoCompleteQuery query = new AutoCompleteQuery(optionMapping(focusedName, focusedVal));
        CommandAutoCompleteInteraction interaction = (CommandAutoCompleteInteraction) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[]{CommandAutoCompleteInteraction.class},
                (_, method, _) -> switch (method.getName()) {
                    case "getName" -> name;
                    case "getSubcommandName" -> subcommand;
                    case "getUser" -> user;
                    case "getFocusedOption" -> query;
                    case "replyChoices" -> {
                        called.set(true);
                        yield null;
                    }
                    default -> defaultReturn(method.getReturnType());
                });
        bot.onCommandAutoCompleteInteraction(new CommandAutoCompleteInteractionEvent(null, 0L, interaction));
        assertFalse(called.get());
    }

    private static User mockUser(long userId) {
        return (User) Proxy.newProxyInstance(
                RecommendOsuBotTest.class.getClassLoader(),
                new Class<?>[]{User.class},
                (_, method, _) -> "getIdLong".equals(method.getName()) ? userId : defaultReturn(method.getReturnType()));
    }

    private static InteractionHook mockHook(RecordedReply recorded, CompletableFuture<RecordedReply> future) {
        return (InteractionHook) Proxy.newProxyInstance(
                RecommendOsuBotTest.class.getClassLoader(),
                new Class<?>[]{InteractionHook.class},
                (_, method, args) -> switch (method.getName()) {
                    case "sendMessage" -> {
                        recorded.text = String.valueOf(args[0]);
                        yield mockWebhookAction(recorded, future);
                    }
                    case "sendMessageEmbeds" -> {
                        collectEmbeds(args, recorded.embeds);
                        yield mockWebhookAction(recorded, future);
                    }
                    default -> defaultReturn(method.getReturnType());
                });
    }

    private static ReplyCallbackAction mockReplyAction(
            RecordedReply recorded,
            CompletableFuture<RecordedReply> future,
            InteractionHook hook,
            AtomicBoolean acknowledged
    ) {
        return (ReplyCallbackAction) Proxy.newProxyInstance(
                RecommendOsuBotTest.class.getClassLoader(),
                new Class<?>[]{ReplyCallbackAction.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "setContent" -> {
                        recorded.text = String.valueOf(args[0]);
                        yield proxy;
                    }
                    case "setEmbeds", "addEmbeds" -> {
                        collectEmbeds(args, recorded.embeds);
                        yield proxy;
                    }
                    case "setComponents" -> {
                        collectComponents(args, recorded.components);
                        yield proxy;
                    }
                    case "setEphemeral" -> {
                        recorded.ephemeral = (Boolean) args[0];
                        yield proxy;
                    }
                    case "complete" -> {
                        acknowledged.set(true);
                        yield hook;
                    }
                    case "queue" -> {
                        acknowledged.set(true);
                        if (future != null) future.complete(recorded);
                        yield null;
                    }
                    default -> proxy;
                });
    }

    private static MessageEditCallbackAction mockEditAction(RecordedReply recorded, CompletableFuture<RecordedReply> future) {
        return (MessageEditCallbackAction) Proxy.newProxyInstance(
                RecommendOsuBotTest.class.getClassLoader(),
                new Class<?>[]{MessageEditCallbackAction.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "setContent" -> {
                        recorded.text = String.valueOf(args[0]);
                        yield proxy;
                    }
                    case "setComponents" -> {
                        collectComponents(args, recorded.components);
                        yield proxy;
                    }
                    case "setEmbeds" -> {
                        recorded.embeds.clear();
                        collectEmbeds(args, recorded.embeds);
                        yield proxy;
                    }
                    case "queue" -> {
                        future.complete(recorded);
                        yield null;
                    }
                    default -> proxy;
                });
    }

    private static WebhookMessageCreateAction<?> mockWebhookAction(RecordedReply recorded, CompletableFuture<RecordedReply> future) {
        return (WebhookMessageCreateAction<?>) Proxy.newProxyInstance(
                RecommendOsuBotTest.class.getClassLoader(),
                new Class<?>[]{WebhookMessageCreateAction.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "setEphemeral" -> {
                        recorded.ephemeral = (Boolean) args[0];
                        yield proxy;
                    }
                    case "setComponents" -> {
                        collectComponents(args, recorded.components);
                        yield proxy;
                    }
                    case "addEmbeds" -> {
                        collectEmbeds(args, recorded.embeds);
                        yield proxy;
                    }
                    case "queue" -> {
                        future.complete(recorded);
                        yield null;
                    }
                    default -> proxy;
                });
    }

    @SuppressWarnings("unchecked")
    private static CommandListUpdateAction mockCommandListUpdateAction(AtomicInteger counter) {
        return (CommandListUpdateAction) Proxy.newProxyInstance(
                RecommendOsuBotTest.class.getClassLoader(),
                new Class<?>[]{CommandListUpdateAction.class},
                (proxy, method, args) -> {
                    if ("queue".equals(method.getName())) {
                        counter.incrementAndGet();
                        if (args != null && args.length >= 1 && args[0] instanceof Consumer<?> c) {
                            ((Consumer<List<Command>>) c).accept(List.of());
                        }
                        return null;
                    }
                    return proxy;
                });
    }

    private static OptionMapping optionMapping(String name, Object value) {
        OptionType type;
        if (value instanceof Boolean) {
            type = OptionType.BOOLEAN;
        } else if (value instanceof Integer || value instanceof Long) {
            type = OptionType.INTEGER;
        } else {
            type = OptionType.STRING;
        }
        DataObject data = DataObject.empty()
                .put("type", type.getKey())
                .put("name", name)
                .put("value", value);
        return new OptionMapping(data, null, null, null);
    }

    private static void collectEmbeds(Object[] args, List<MessageEmbed> out) {
        if (args == null) return;
        for (Object arg : args) {
            if (arg instanceof MessageEmbed e) {
                out.add(e);
            } else if (arg instanceof MessageEmbed[] arr) {
                for (MessageEmbed e : arr) out.add(e);
            } else if (arg instanceof Collection<?> col) {
                for (Object item : col) if (item instanceof MessageEmbed e) out.add(e);
            }
        }
    }

    private static void collectComponents(Object[] args, List<ActionRow> out) {
        if (args == null) return;
        for (Object arg : args) {
            if (arg instanceof ActionRow row) {
                out.add(row);
            } else if (arg instanceof Object[] arr) {
                for (Object item : arr) if (item instanceof ActionRow row) out.add(row);
            } else if (arg instanceof Collection<?> col) {
                for (Object item : col) if (item instanceof ActionRow row) out.add(row);
            }
        }
    }

    private static Object defaultReturn(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == double.class) return 0.0;
        return null;
    }

    private void expireActiveView(String recId) throws Exception {
        Field f = RecommendOsuBot.class.getDeclaredField("activeViews");
        f.setAccessible(true);
        Map<?, ?> views = (Map<?, ?>) f.get(bot);
        Object session = views.get(recId);
        Field touched = session.getClass().getDeclaredField("lastTouchedMs");
        touched.setAccessible(true);
        touched.setLong(session, System.currentTimeMillis() - RecommendOsuBot.VIEW_TIMEOUT_MS - 1_000L);
    }

    private static List<Recommendation> sampleRecommendations(int count) {
        List<Recommendation> rows = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) {
            rows.add(new Recommendation(
                    String.valueOf(1000 + i), "10", (long) i, "Map " + i, "Artist " + i, "Mapper", "Insane",
                    "ranked", "NM", 5.5, 4.0, 8.5, 9.2, 6.0, 1000, 190.0, null, null, 120.0, 500,
                    300.0, 100.0, 100.0, 100.0, 0.0, 0.9, 0.9, 0.9, 0.9, 0.9
            ));
        }
        return rows;
    }

    private static void respondJson(HttpExchange ex, int status, Object payload) throws IOException {
        byte[] bytes = JsonSupport.MAPPER.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
