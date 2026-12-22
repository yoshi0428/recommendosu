package com.recommendosu.bot;

import com.recommendosu.shared.dto.BotPresetResponse;
import com.recommendosu.shared.dto.ChangelogEntry;
import com.recommendosu.shared.dto.RecommendationResponse;
import com.recommendosu.shared.dto.RecommendationSettings;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SlashCommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class BotClientAndHelpTest {

    @Test
    void backendClientSendsKeyHeadersHandlesErrorsAndLinksCrud() throws Exception {
        AtomicReference<String> seenKey = new AtomicReference<>(), seenDiscordId = new AtomicReference<>(),
                seenLinked = new AtomicReference<>(), linkedUser = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/bot/recommend", ex -> {
            seenKey.set(ex.getRequestHeaders().getFirst("X-Bot-Key"));
            seenDiscordId.set(ex.getRequestHeaders().getFirst("X-Discord-User-Id"));
            seenLinked.set(ex.getRequestHeaders().getFirst("X-Linked-Player"));
            respond(ex, 200, "{\"recommendation_id\":\"rec1\",\"player_id\":42,\"total_count\":0,\"offset\":0,\"recommendations\":[]}");
        });
        server.createContext("/api/v1/bot/players/missing", ex ->
                respond(ex, 404, "{\"detail\":\"osu! player 'missing' was not found.\"}"));
        server.createContext("/api/v1/bot/players/boom", ex ->
                respond(ex, 500, "{\"detail\":\"Internal server error.\"}"));
        server.createContext("/api/v1/bot/links/99", ex -> {
            switch (ex.getRequestMethod()) {
                case "PUT" -> { linkedUser.set("{\"player_id\":42,\"username\":\"peppy\"}"); respond(ex, 200, linkedUser.get()); }
                case "GET" -> respond(ex, linkedUser.get() == null ? 404 : 200,
                        linkedUser.get() == null ? "{\"detail\":\"No linked osu! account.\"}" : linkedUser.get());
                case "DELETE" -> respond(ex, 200, "{\"deleted\":" + (linkedUser.getAndSet(null) != null) + "}");
                default -> respond(ex, 405, "{}");
            }
        });
        server.createContext("/api/v1/changelog", ex ->
                respond(ex, 200, "[{\"date\":\"2026-11-01\",\"title\":\"Bot\",\"changes\":[\"Added /changelog\"]}]"));
        AtomicReference<String> savedPreset = new AtomicReference<>();
        server.createContext("/api/v1/bot/presets/99", ex -> {
            String path = ex.getRequestURI().getRawPath();
            switch (ex.getRequestMethod()) {
                case "PUT" -> {
                    savedPreset.set("{\"name\":\"DT Farm\",\"settings\":{\"beatmap_status\":\"ranked\",\"mods\":[\"DT\"]},\"created_at\":\"2026-01-01T00:00:00Z\",\"updated_at\":\"2026-01-01T00:00:00Z\"}");
                    respond(ex, 200, savedPreset.get());
                }
                case "GET" -> {
                    if (path.endsWith("/99")) {
                        respond(ex, 200, savedPreset.get() == null ? "[]" : "[" + savedPreset.get() + "]");
                    } else {
                        respond(ex, savedPreset.get() == null ? 404 : 200,
                                savedPreset.get() == null ? "{\"detail\":\"Preset not found.\"}" : savedPreset.get());
                    }
                }
                case "DELETE" -> respond(ex, 200, "{\"deleted\":" + (savedPreset.getAndSet(null) != null) + "}");
                default -> respond(ex, 405, "{}");
            }
        });
        server.start();
        try {
            BackendClient client = new BackendClient("http://127.0.0.1:" + server.getAddress().getPort(), "secret-key");

            RecommendationSettings req = new RecommendationSettings();
            req.playerId = 42L;
            RecommendationResponse rec = client.recommend(req, 555L, true);
            assertEquals("rec1", rec.recommendationId());
            assertEquals("secret-key", seenKey.get());
            assertEquals("555", seenDiscordId.get());
            assertEquals("true", seenLinked.get());

            assertTrue(assertThrows(BackendClient.BackendException.class, () -> client.getPlayer("missing")).getMessage().contains("not found"));
            assertTrue(assertThrows(BackendClient.BackendException.class, () -> client.getPlayer("boom")).getMessage().contains("Something went wrong"));

            assertEquals(Optional.empty(), client.getLink(99L));
            assertEquals("peppy", client.setLink(99L, 42L, "peppy").username());
            assertEquals("peppy", client.getLink(99L).orElseThrow().username());
            assertTrue(client.deleteLink(99L));
            assertEquals(Optional.empty(), client.getLink(99L));

            List<ChangelogEntry> cl = client.changelog();
            assertEquals(1, cl.size());
            assertEquals("Bot", cl.getFirst().title());

            assertEquals(List.of(), client.listPresets(99L));
            assertEquals(Optional.empty(), client.getPreset(99L, "DT Farm"));
            BotPresetResponse preset = client.savePreset(99L, "DT Farm", new RecommendationSettings());
            assertEquals("DT Farm", preset.name());
            assertEquals(1, client.listPresets(99L).size());
            assertEquals("DT Farm", client.getPreset(99L, "DT Farm").orElseThrow().name());
            assertTrue(client.deletePreset(99L, "DT Farm"));
            assertFalse(client.deletePreset(99L, "DT Farm"));
            assertEquals(Optional.empty(), client.getPreset(99L, "DT Farm"));
        } finally {
            server.stop(0);
        }

        BackendClient dead = new BackendClient("http://127.0.0.1:1/", "secret-key");
        assertTrue(assertThrows(BackendClient.BackendException.class, () -> dead.getPlayer("anyone")).getMessage().contains("unreachable"));
    }

    @Test
    void backendClientCoversClassifyPageNonLinkedAndErrorBodies() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/bot/recommend/rec1/page", ex ->
                respond(ex, 200, "{\"recommendation_id\":\"rec1\",\"total_count\":1,\"offset\":0,\"recommendations\":[]}"));
        server.createContext("/api/v1/bot/recommend", ex -> {
            assertNull(ex.getRequestHeaders().getFirst("X-Linked-Player"));
            respond(ex, 200, "{\"recommendation_id\":\"rec1\",\"player_id\":42,\"total_count\":0,\"offset\":0,\"recommendations\":[]}");
        });
        server.createContext("/api/v1/bot/classify/129891", ex ->
                respond(ex, 200, "{\"beatmap_id\":\"129891\",\"beatmapset_id\":\"1\",\"title\":\"T\",\"artist\":\"A\",\"creator\":\"C\",\"version\":\"V\",\"beatmap_status\":\"ranked\",\"star_rating\":6.0,\"predictions\":{\"NM1\":0.5}}"));
        server.createContext("/api/v1/bot/players/plain400", ex -> respond(ex, 400, "plain text error"));
        server.createContext("/api/v1/bot/players/empty400", ex -> respond(ex, 400, "   "));
        server.createContext("/api/v1/bot/players/badjson", ex -> respond(ex, 200, "{not valid json"));
        server.createContext("/api/v1/bot/presets/77", ex -> respond(ex, 200, "{not valid json"));
        server.createContext("/api/v1/changelog", ex -> respond(ex, 200, "{not valid json"));
        server.createContext("/api/v1/bot/links/77", ex -> respond(ex, 200, "{\"deleted\":false}"));
        server.start();
        try {
            BackendClient client = new BackendClient("http://127.0.0.1:" + server.getAddress().getPort() + "/", "key");
            assertEquals("rec1", client.recommend(new RecommendationSettings(), 1L, false).recommendationId());
            assertEquals(1, client.recommendationPage("rec1", 1L, 0, 50).totalCount());
            assertEquals("129891", client.classify("129891").beatmapId());
            assertFalse(client.deleteLink(77L));

            assertEquals("plain text error", assertThrows(BackendClient.BackendException.class, () -> client.getPlayer("plain400")).getMessage());
            assertEquals("Request failed.", assertThrows(BackendClient.BackendException.class, () -> client.getPlayer("empty400")).getMessage());
            assertTrue(assertThrows(BackendClient.BackendException.class, () -> client.getPlayer("badjson")).getMessage().contains("Something went wrong"));
            assertTrue(assertThrows(BackendClient.BackendException.class, () -> client.listPresets(77L)).getMessage().contains("Something went wrong"));
            assertTrue(assertThrows(BackendClient.BackendException.class, client::changelog).getMessage().contains("Something went wrong"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void helpExamplesAndSlashCommandsMatchAndFitDiscordLimits() {
        List<CommandData> commands = RecommendOsuBot.buildCommands();
        assertEquals(9, commands.size());
        SlashCommandData presetCmd = (SlashCommandData) commands.stream()
                .filter(c -> c.getName().equals("preset")).findFirst().orElseThrow();
        assertEquals(List.of("save", "list", "delete"),
                presetCmd.getSubcommands().stream().map(SubcommandData::getName).toList());
        SlashCommandData rec = (SlashCommandData) commands.stream()
                .filter(c -> c.getName().equals("rec")).findFirst().orElseThrow();
        assertEquals(15, rec.getOptions().size());

        BotHelp.HelpParts parts = BotHelp.helpEmbedParts();
        assertTrue(parts.title().length() <= 256);
        StringBuilder allText = new StringBuilder(parts.title()).append('\n').append(parts.description());
        int total = parts.title().length() + parts.description().length();
        for (BotHelp.Field f : parts.fields()) {
            assertTrue(f.name().length() <= 256 && f.value().length() <= 1024);
            total += f.name().length() + f.value().length();
            allText.append('\n').append(f.name()).append('\n').append(f.value());
        }
        assertTrue(total <= 6000);
        String helpBody = allText.toString();
        for (OptionData opt : rec.getOptions()) {
            assertTrue(helpBody.contains(opt.getName()), "/help text is missing /rec option: " + opt.getName());
        }

        for (BotHelp.Example ex : BotHelp.EXAMPLES) {
            Map<String, Object> opts = ex.options();
            Map<String, String> ranges = new LinkedHashMap<>();
            for (String rf : BotOptions.RANGE_FILTER_NAMES) {
                if (opts.containsKey(rf)) {
                    ranges.put(rf, String.valueOf(opts.get(rf)));
                }
            }
            RecommendationSettings built = BotOptions.buildSettings(
                    1L,
                    opts.containsKey("mods") ? String.valueOf(opts.get("mods")) : null,
                    opts.containsKey("exact_mods") ? (Boolean) opts.get("exact_mods") : null,
                    opts.containsKey("hide") ? BotOptions.HIDE_CHOICES.get(String.valueOf(opts.get("hide"))) : null,
                    opts.containsKey("status") ? BotOptions.STATUS_CHOICES.get(String.valueOf(opts.get("status"))) : null,
                    ranges);
            assertEquals(1L, built.playerId);
        }
    }

    private static void respond(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
