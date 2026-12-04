package com.recommendosu.bot;

import com.recommendosu.shared.dto.BotPlayerResponse;
import com.recommendosu.shared.dto.ChangelogEntry;
import com.recommendosu.shared.dto.RecommendationResponse;
import com.recommendosu.shared.dto.RecommendationSettings;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SlashCommandData;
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
        } finally {
            server.stop(0);
        }

        BackendClient dead = new BackendClient("http://127.0.0.1:1", "secret-key");
        assertTrue(assertThrows(BackendClient.BackendException.class, () -> dead.getPlayer("anyone")).getMessage().contains("unreachable"));
    }

    @Test
    void helpExamplesAndSlashCommandsMatchAndFitDiscordLimits() {
        List<CommandData> commands = RecommendOsuBot.buildCommands();
        assertEquals(6, commands.size());
        SlashCommandData rec = (SlashCommandData) commands.stream()
                .filter(c -> c.getName().equals("rec")).findFirst().orElseThrow();
        assertEquals(14, rec.getOptions().size());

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
