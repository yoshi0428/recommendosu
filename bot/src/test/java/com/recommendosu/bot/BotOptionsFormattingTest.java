package com.recommendosu.bot;

import com.recommendosu.shared.JsonSupport;
import com.recommendosu.shared.Mods;
import com.recommendosu.shared.dto.BotClassifyResponse;
import com.recommendosu.shared.dto.Recommendation;
import com.recommendosu.shared.dto.RecommendationSettings;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BotOptionsFormattingTest {

    @Test
    void parseModsValidAndBadInputs() {
        BotOptions.ParsedMods p1 = BotOptions.parseMods("hd, dt + hr");
        assertEquals(List.of("HD", "DT", "HR"), p1.required());
        assertTrue(p1.excluded().isEmpty());
        assertFalse(p1.exact());

        BotOptions.ParsedMods p2 = BotOptions.parseMods("~fl -dt");
        assertEquals(List.of("FL"), p2.allowed());
        assertEquals(List.of("DT"), p2.excluded());

        for (String bad : List.of("H", "ZZ", "HD -HD", "~FL -FL")) {
            assertThrows(BotOptions.OptionException.class, () -> BotOptions.parseMods(bad));
        }
    }

    @Test
    void requestingDefaultExcludedModLiftsExclusionAndExactModsValidation() {
        BotOptions.ModFilter defaults = BotOptions.modSettings(null, false);
        assertEquals(List.of(), defaults.mods());
        assertEquals(List.of("EZ", "HT", "FL"), defaults.excludedMods());
        assertFalse(defaults.exactMods());

        BotOptions.ModFilter adjusted = BotOptions.modSettings("~FL -DT", false);
        assertEquals(List.of(), adjusted.mods());
        assertEquals(List.of("EZ", "HT", "DT"), adjusted.excludedMods());

        BotOptions.ModFilter flRequested = BotOptions.modSettings("FL", false);
        assertEquals(List.of("FL"), flRequested.mods());
        assertEquals(List.of("EZ", "HT"), flRequested.excludedMods());

        BotOptions.ModFilter prefixExact = BotOptions.modSettings("=HDDT", null);
        assertEquals(prefixExact, BotOptions.modSettings("HDDT", true));
        assertTrue(prefixExact.exactMods());
        assertEquals(List.of(), prefixExact.excludedMods());
        assertEquals(List.of("NM"), BotOptions.modSettings("=NM", null).mods());

        assertThrows(BotOptions.OptionException.class, () -> BotOptions.modSettings(null, true));
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.modSettings("=EZHR", null));
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.modSettings("=HDDT -FL", null));
    }

    @Test
    void parseRangeValidAndBadInputs() {
        BotOptions.RangeBounds b1 = BotOptions.parseRange("stars", "5.5-6.5");
        assertEquals(5.5, b1.low().doubleValue(), 1e-9);
        assertEquals(6.5, b1.high().doubleValue(), 1e-9);

        BotOptions.RangeBounds b2 = BotOptions.parseRange("bpm", ">=200");
        assertEquals(200.0, b2.low().doubleValue(), 1e-9);
        assertNull(b2.high());

        BotOptions.RangeBounds bPlus = BotOptions.parseRange("stars", "6+");
        assertEquals(6.0, bPlus.low().doubleValue(), 1e-9);
        assertNull(bPlus.high());

        BotOptions.RangeBounds b3 = BotOptions.parseRange("ar", "<9.5");
        assertNull(b3.low());
        assertEquals(9.5, b3.high().doubleValue(), 1e-9);

        BotOptions.RangeBounds b4 = BotOptions.parseRange("length", "1:30-3:00");
        assertEquals(90.0, b4.low().doubleValue(), 1e-9);
        assertEquals(180.0, b4.high().doubleValue(), 1e-9);

        assertThrows(BotOptions.OptionException.class, () -> BotOptions.parseRange("stars", "5"));
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.parseRange("stars", "7-6"));
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.parseRange("stars", "-"));
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.parseRange("length", "1:60-2:00"));
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.parseRange("combo", "100.5-200"));
    }

    @Test
    void optionsMapToValidRecommendationSettingsAndHideCoversAllChoices() {
        RecommendationSettings defaults = BotOptions.buildSettings(42L, null, null, null, null, null);
        assertEquals(42L, defaults.playerId);
        assertEquals(List.of(), defaults.mods);
        assertEquals(Mods.DEFAULT_EXCLUDED_MODS, defaults.excludedMods);
        assertFalse(defaults.exactMods);

        assertEquals(4, BotOptions.HIDE_OPTIONS.size());
        BotOptions.HIDE_CHOICES.values().forEach(code -> assertTrue(BotOptions.HIDE_OPTIONS.containsKey(code)));

        Map<String, String> ranges = Map.of(
                "stars", "5.5-6.5", "bpm", "180+", "pp", "300-500", "date", "2015-2022",
                "length", "1:00-2:30", "combo", "500-1500", "ar", "<9.8", "od", "8-9.5", "cs", "3.5-4.5"
        );
        RecommendationSettings full = BotOptions.buildSettings(42L, "HDDT", true, "played_recent", "ranked", ranges);
        RecommendationSettings parsed = JsonSupport.MAPPER.treeToValue(JsonSupport.MAPPER.valueToTree(full), RecommendationSettings.class);
        assertDoesNotThrow(parsed::normalizeAndValidate);
        assertEquals(42L, parsed.playerId);
        assertTrue(parsed.exactMods && parsed.excludeAlreadyPlayed && parsed.excludeRecentPlays);
        assertEquals(List.of("ranked"), parsed.beatmapStatuses);
        assertEquals(5.5, parsed.minStars, 1e-9);
        assertEquals(6.5, parsed.maxStars, 1e-9);
        assertEquals("2015-01-01", parsed.minDate);
        assertEquals("2022-12-31", parsed.maxDate);
    }

    @Test
    void beatmapIdParsingHandlesAllUrlFormsAndRejectsSetsAndGarbage() {
        for (String input : List.of(
                "129891",
                "https://osu.ppy.sh/b/129891",
                "https://osu.ppy.sh/beatmaps/129891",
                "https://osu.ppy.sh/beatmapsets/39804#osu/129891",
                "https://osu.ppy.sh/p/beatmap?b=129891"
        )) {
            assertEquals("129891", BotOptions.parseBeatmapId(input));
        }
        BotOptions.OptionException setErr = assertThrows(BotOptions.OptionException.class,
                () -> BotOptions.parseBeatmapId("https://osu.ppy.sh/beatmapsets/39804"));
        assertTrue(setErr.getMessage().contains("#osu/"));
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.parseBeatmapId("not a beatmap"));
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.parseBeatmapId(""));
    }

    @Test
    void markdownLinkTextEscapingAndFormatting() {
        assertEquals("A - B (feat. C)", BotFormatter.linkText("A - B (feat. C)"));
        assertEquals("one * star", BotFormatter.linkText("one * star"));
        assertEquals("paired [brackets]", BotFormatter.linkText("paired [brackets]"));
        assertFalse(BotFormatter.linkText("*bold*").contains("*"));
        assertFalse(BotFormatter.linkText("_italic_").contains("_"));
        assertFalse(BotFormatter.linkText("unbalanced [bracket").contains("["));
        assertTrue(BotFormatter.escapeMarkdown("# Heading").startsWith("\\#"));
        assertTrue(BotFormatter.escapeMarkdown("> quote").startsWith("\\>"));

        assertEquals("10.33", BotFormatter.truncateDecimals(10.3333, 2));
        assertEquals("9.8", BotFormatter.truncateDecimals(9.799999999999999, 2));
        assertEquals("4", BotFormatter.truncateDecimals(4.0, 2));
        assertEquals("2:05", BotFormatter.formatLength(125.4));

        BotFormatter.FormattedPredictions fp = BotFormatter.formatPredictions(
                Map.of("NM1", 0.05, "NM2", 0.80, "NM3", 0.10, "NM4", 0.03, "NM5", 0.02)
        );
        assertEquals("Streams", fp.bestSkill());
        assertTrue(fp.lines().contains("**`Streams`"));

        BotClassifyResponse longMap = new BotClassifyResponse(
                "100", "10", "T".repeat(200), "A".repeat(100), "Mapper", "V".repeat(50),
                "ranked", 6.5, Map.of("NM1", 0.6, "NM2", 0.1, "NM3", 0.1, "NM4", 0.1, "NM5", 0.1)
        );
        String title = BotFormatter.formatBeatmapTitle(longMap);
        assertTrue(title.length() <= BotFormatter.EMBED_TITLE_LIMIT && !title.contains("\\"));

        Recommendation fullRow = new Recommendation(
                "129891", "39804", 1L, "Freedom Dive", "xi", "Nakagawa-Kanon", "Four Dimensions",
                "ranked", "HD", 6.0, 4.0, 9.0, 9.3, 7.25, 2385, 222.0, null, null, 250.0, 1900,
                600.0, 200.0, 250.0, 150.0, 0.0, 0.9, 1.0, 0.9, 0.8, 0.9
        );
        String formatted = BotFormatter.formatRecommendation(1, fullRow);
        assertTrue(formatted.contains("[xi - Freedom Dive](https://osu.ppy.sh/b/129891)"));
        assertTrue(formatted.contains("**+HD**") && formatted.contains("600pp") && formatted.contains("222 BPM"));

        Recommendation sparseRow = new Recommendation(
                "non-numeric", "1", 2L, "Test", "Art", "Map", "Hard",
                "loved", "NM", 5.0, 4.0, 8.0, 9.0, 5.0, null, null, null, null, 90.0, 300,
                null, null, null, null, null, 0.5, 0.5, 0.5, 0.5, 0.5
        );
        String sparseFormatted = BotFormatter.formatRecommendation(2, sparseRow);
        assertFalse(sparseFormatted.contains("https://osu.ppy.sh/b/") || sparseFormatted.contains("pp") || sparseFormatted.contains("BPM"));
        assertTrue(sparseFormatted.contains("**NM**"));
    }

    @Test
    void presetValidationOverridesAndSummaryWorkAsExpected() {
        assertEquals("DT Farm", BotOptions.validatePresetName("  DT Farm  "));
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.validatePresetName("   "));
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.validatePresetName("A".repeat(25)));

        RecommendationSettings base = BotOptions.buildSettings(
                null, "DT", false, "played", "ranked", Map.of("bpm", "180-220", "stars", "6+"));
        assertEquals("Status: Ranked · Mods: DT · Stars: ≥ 6 · BPM: 180–220",
                BotFormatter.summarizePresetSettings(base));
        assertEquals("Default settings", BotFormatter.summarizePresetSettings(new RecommendationSettings()));

        // Overriding bpm replaces both min and max bounds without mutating base.
        RecommendationSettings merged = BotOptions.applyOverrides(
                base, null, null, null, null, Map.of("bpm", "240+"));
        assertEquals(240.0, merged.minBpm, 1e-9);
        assertNull(merged.maxBpm);
        assertEquals(List.of("ranked"), merged.beatmapStatuses);
        assertEquals(List.of("DT"), merged.mods);
        assertEquals(180.0, base.minBpm, 1e-9);
        assertEquals(220.0, base.maxBpm, 1e-9);
    }

    @Test
    void edgeCasesInRangeAndModParsing() {
        // Range operators: <=, >, low-only "5-", high-only "-7", bare seconds length, negative/non-finite/future year
        assertEquals(9.5, BotOptions.parseRange("ar", "<=9.5").high().doubleValue(), 1e-9);
        assertEquals(5.0, BotOptions.parseRange("stars", ">5").low().doubleValue(), 1e-9);
        assertEquals(5.0, BotOptions.parseRange("stars", "5-").low().doubleValue(), 1e-9);
        assertNull(BotOptions.parseRange("stars", "5-").high());
        assertEquals(7.0, BotOptions.parseRange("stars", "-7").high().doubleValue(), 1e-9);
        assertNull(BotOptions.parseRange("stars", "-7").low());
        assertEquals(120.0, BotOptions.parseRange("length", "120+").low().doubleValue(), 1e-9);
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.parseRange("stars", "NaN+"));
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.parseRange("stars", "-5-6"));

        // Duplicate mods, exact with ~, buildSettings errors
        assertEquals(List.of("HD"), BotOptions.parseMods("HD HD").required());
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.modSettings("=HDDT ~FL", null));
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.buildSettings(1L, null, null, "bad_hide", null, null));
        Map<String, String> unknownRange = Map.of("unknown", "1-2");
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.buildSettings(1L, null, null, null, null, unknownRange));
        Map<String, String> blankRange = Map.of("stars", "   ");
        assertDoesNotThrow(() -> BotOptions.buildSettings(1L, null, null, null, null, blankRange));
    }

    @Test
    void edgeCasesInApplyOverrides() {
        // applyOverrides: null base, all range fields, mods/hide/status overrides, invalid hide/range
        RecommendationSettings fromNull = BotOptions.applyOverrides(
                null, "HR", true, "recent", "loved",
                Map.of("date", "2020", "stars", "5-6", "bpm", "180-200", "pp", "200-300",
                        "cs", "4-5", "ar", "9-10", "od", "8-9", "length", "1:30-2:00", "combo", "500-1000"));
        assertTrue(fromNull.exactMods);
        assertEquals(List.of("loved"), fromNull.beatmapStatuses);
        assertFalse(fromNull.excludeAlreadyPlayed);
        assertTrue(fromNull.excludeRecentPlays);
        assertEquals("2020-01-01", fromNull.minDate);
        assertEquals("2020-12-31", fromNull.maxDate);
        assertEquals(500.0, fromNull.minCombo, 1e-9);
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.applyOverrides(null, null, null, "bad", null, null));
        Map<String, String> badRange = Map.of("bad", "1-2");
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.applyOverrides(null, null, null, null, null, badRange));
    }

    @Test
    void edgeCasesInPresetSummariesAndStatusParsing() {
        // summarizePresetSettings branches: null, hide variants, exact empty/non-empty, custom excluded, same min/max, max-only, decimal, length
        assertEquals("Default settings", BotFormatter.summarizePresetSettings(null));
        RecommendationSettings s1 = BotOptions.buildSettings(null, "=HDDT", true, "played_recent", "all", Map.of("date", "2020", "stars", "<6.5", "length", "1:30-2:05"));
        String sum1 = BotFormatter.summarizePresetSettings(s1);
        assertTrue(sum1.contains("Status: All"));
        assertTrue(sum1.contains("Hide: Played & recent"));
        assertTrue(sum1.contains("Exact mods: HDDT"));
        assertTrue(sum1.contains("Date: 2020"));
        assertTrue(sum1.contains("Stars: ≤ 6.5"));
        assertTrue(sum1.contains("Length: 1:30–2:05"));

        // Multi-select status parsing and summary formatting
        assertEquals(List.of("ranked", "wip", "graveyard"), BotOptions.parseStatuses("graveyard, WIP ranked"));
        assertEquals(BotOptions.UNRANKED_STATUSES, BotOptions.parseStatuses("unranked"));
        assertEquals(Mods.BEATMAP_STATUSES, BotOptions.parseStatuses("all"));
        assertEquals(Mods.DEFAULT_BEATMAP_STATUSES, BotOptions.parseStatuses("default"));
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.parseStatuses("bogus"));
        RecommendationSettings sUnranked = BotOptions.buildSettings(null, null, null, null, "unranked", null);
        assertEquals("Status: Unranked", BotFormatter.summarizePresetSettings(sUnranked));
        RecommendationSettings sWip = BotOptions.buildSettings(null, null, null, null, "wip graveyard", null);
        assertEquals("Status: WIP, Graveyard", BotFormatter.summarizePresetSettings(sWip));

        RecommendationSettings s2 = new RecommendationSettings();
        s2.excludeAlreadyPlayed = false;
        s2.excludeRecentPlays = false;
        s2.exactMods = true;
        s2.mods = null;
        s2.excludedMods = null;
        String sum2 = BotFormatter.summarizePresetSettings(s2);
        assertTrue(sum2.contains("Hide: Nothing"));
        assertTrue(sum2.contains("Exact mods: Any"));

        RecommendationSettings s3 = BotOptions.buildSettings(null, "~EZ ~HT ~FL", false, "recent", "all", null);
        String sum3 = BotFormatter.summarizePresetSettings(s3);
        assertTrue(sum3.contains("Hide: Recent only"));
        assertTrue(sum3.contains("Excluded: None"));

        RecommendationSettings s4 = BotOptions.buildSettings(null, "-DT", false, "played", "all", null);
        assertTrue(BotFormatter.summarizePresetSettings(s4).contains("Excluded: EZ, HT, FL, DT"));
    }

    @Test
    void parseDateRangeSupportsRelativeFullDatesMonthsYearsAndSummaries() {
        LocalDate today = LocalDate.of(2026, 12, 28);
        assertEquals(new BotOptions.DateBounds("2026-11-28", null), BotOptions.parseDateRange("30d", today));
        assertEquals(new BotOptions.DateBounds("2026-09-28", null), BotOptions.parseDateRange("last 3m", today));
        assertEquals(new BotOptions.DateBounds("2025-12-28", null), BotOptions.parseDateRange("1y", today));
        assertEquals(new BotOptions.DateBounds("2025-11-01", "2025-11-30"), BotOptions.parseDateRange("2025-11", today));
        assertEquals(new BotOptions.DateBounds("2025-06-01", "2026-01-15"), BotOptions.parseDateRange("2025-06-01..2026-01-15", today));
        assertEquals(new BotOptions.DateBounds("2020-01-01", "2025-12-31"), BotOptions.parseDateRange("2020-2025", today));
        assertEquals(new BotOptions.DateBounds("2025-06-01", null), BotOptions.parseDateRange(">=2025-06-01", today));
        assertEquals(new BotOptions.DateBounds(null, "2024-05-31"), BotOptions.parseDateRange("<2024-05", today));

        assertThrows(BotOptions.OptionException.class, () -> BotOptions.parseDateRange("2026-01-01..2025-01-01", today));
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.parseDateRange("0d", today));
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.parseDateRange("2006-01-01", today));
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.parseDateRange("not-a-date", today));

        RecommendationSettings built = BotOptions.buildSettings(null, null, null, null, null, Map.of("date", "2025-06-01..2026-01-15"));
        assertEquals("2025-06-01", built.minDate);
        assertEquals("2026-01-15", built.maxDate);
        assertEquals("Date: 2025-06-01–2026-01-15", BotFormatter.summarizePresetSettings(built));
    }

    @Test
    void parseDateRangeEdgeSeparatorsAndSingleBoundSummaries() {
        LocalDate today = LocalDate.of(2026, 12, 28);
        assertEquals(new BotOptions.DateBounds("2025-01-01", "2025-06-01"), BotOptions.parseDateRange("2025-01-01 to 2025-06-01", today));
        assertEquals(new BotOptions.DateBounds("2020-01-01", null), BotOptions.parseDateRange("2020-", today));
        assertEquals(new BotOptions.DateBounds(null, "2020-12-31"), BotOptions.parseDateRange("-2020", today));
        assertEquals(new BotOptions.DateBounds("2025-11-15", "2025-11-15"), BotOptions.parseDateRange("2025-11-15", today));
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.parseDateRange("..", today));
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.parseDateRange("-", today));
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.parseDateRange("   ", today));

        RecommendationSettings minOnly = BotOptions.buildSettings(null, null, null, null, null, Map.of("date", ">=2025-06-01"));
        assertEquals("Date: ≥ 2025-06-01", BotFormatter.summarizePresetSettings(minOnly));
        RecommendationSettings minYearOnly = BotOptions.buildSettings(null, null, null, null, null, Map.of("date", "2024+"));
        assertEquals("Date: ≥ 2024", BotFormatter.summarizePresetSettings(minYearOnly));
        RecommendationSettings maxOnly = BotOptions.buildSettings(null, null, null, null, null, Map.of("date", "<=2024-06-15"));
        assertEquals("Date: ≤ 2024-06-15", BotFormatter.summarizePresetSettings(maxOnly));
        RecommendationSettings singleDay = BotOptions.buildSettings(null, null, null, null, null, Map.of("date", "2025-11-15"));
        assertEquals("Date: 2025-11-15", BotFormatter.summarizePresetSettings(singleDay));
    }

    @Test
    void edgeCasesInBeatmapIdEscapeUrlAndLinkText() {
        // Beatmap ID / escape / URL / linkText edge cases
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.parseBeatmapId(null));
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.parseBeatmapId("https://osu.ppy.sh/s/12345"));
        assertEquals("", BotFormatter.escapeMarkdown(null));
        assertEquals("", BotFormatter.escapeMarkdown(""));
        assertNull(BotFormatter.beatmapUrl(null));
        assertNull(BotFormatter.beatmapUrl(""));
        assertFalse(BotFormatter.linkText("]backwards[").contains("["));
        assertFalse(BotFormatter.linkText("[[nested]]").contains("["));
        assertThrows(BotOptions.OptionException.class, () -> BotOptions.validatePresetName(null));
    }
}
