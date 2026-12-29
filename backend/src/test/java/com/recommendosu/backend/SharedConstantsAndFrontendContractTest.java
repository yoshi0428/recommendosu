package com.recommendosu.backend;

import tools.jackson.databind.JsonNode;
import com.recommendosu.shared.JsonSupport;
import com.recommendosu.shared.Mods;
import com.recommendosu.shared.ScoringDefaults;
import com.recommendosu.shared.dto.RecommendationSettings;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Java backend constants ({@link Mods}, {@link ScoringDefaults}) stay in sync
 * with the React frontend and offline Python {@code catalog/db_setup/beatmap_mods.py} without drift.
 */
class SharedConstantsAndFrontendContractTest {

    private static Path repoRoot() {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        if (Files.isDirectory(cwd.resolve("frontend"))) {
            return cwd;
        }
        return cwd.getParent();
    }

    @Test
    void yearLimitsAndDefaultExcludedModsMatchFrontendAndPopulate() throws Exception {
        Path root = repoRoot();
        Path recTs = root.resolve("frontend/src/utils/recommendation.ts");
        Path beatmapModsPy = root.resolve("catalog/db_setup/beatmap_mods.py");
        Assumptions.assumeTrue(Files.isRegularFile(recTs), "frontend sources not present");

        String recSrc = Files.readString(recTs);
        int jsMinYear = Integer.parseInt(extractJsConst(recSrc, "MIN_BEATMAP_YEAR"));
        assertEquals(Mods.MIN_BEATMAP_YEAR, jsMinYear);
        assertTrue(recSrc.contains("getUTCFullYear()"), "getMaxBeatmapYear() should derive dynamically from UTC year");
        assertTrue(Mods.maxBeatmapYear() >= 2026);

        assertEquals(Mods.DEFAULT_EXCLUDED_MODS, extractFirstStringList(extractJsConst(recSrc, "DEFAULT_EXCLUDED_MODS")));
        assertEquals(Mods.INDIVIDUAL_MODS, extractFirstStringList(extractJsConst(recSrc, "INDIVIDUAL_MODS")));
        assertEquals(Mods.BEATMAP_STATUSES, extractFirstStringList(extractJsConst(recSrc, "BEATMAP_STATUSES")));
        assertEquals(Mods.DEFAULT_BEATMAP_STATUSES, extractFirstStringList(extractJsConst(recSrc, "DEFAULT_BEATMAP_STATUSES")));
        Set<Set<String>> jsCombinations = extractStringListSet(extractJsConst(recSrc, "MOD_COMBINATIONS"));
        assertEquals(Mods.MOD_COMBINATIONS, jsCombinations);

        if (Files.isRegularFile(beatmapModsPy)) {
            String modsPySrc = Files.readString(beatmapModsPy);
            Matcher m = Pattern.compile("MOD_VARIANTS[^=]*=\\s*\\{([^}]*)\\}").matcher(modsPySrc);
            assertTrue(m.find(), "MOD_VARIANTS not found in beatmap_mods.py");
            assertEquals(Mods.MOD_COMBINATIONS, extractStringListSet(m.group(1)));
        }
    }

    @Test
    void frontendDefaultSettingsMatchBackendAndPassValidation() throws Exception {
        Path root = repoRoot();
        Path recTs = root.resolve("frontend/src/utils/recommendation.ts");
        Assumptions.assumeTrue(Files.isRegularFile(recTs), "frontend recommendation.ts not present");

        Process checkNode = new ProcessBuilder("which", "node").start();
        Assumptions.assumeTrue(checkNode.waitFor() == 0, "node is not installed");

        String script = "const m = await import(" + JsonSupport.MAPPER.writeValueAsString(recTs.toUri().toString()) + ");"
                + "console.log(JSON.stringify(m.createDefaultSettings()));";
        Process p = new ProcessBuilder("node", "--input-type=module", "-e", script).start();
        String stdout = new String(p.getInputStream().readAllBytes());
        assertEquals(0, p.waitFor(), "node script failed");

        JsonNode jsDefaults = JsonSupport.MAPPER.readTree(stdout);
        RecommendationSettings backendDefaults = new RecommendationSettings();

        // Feature weight tables match
        for (var e : ScoringDefaults.DIFFICULTY_STD_FLOORS.entrySet()) {
            assertEquals(e.getValue(), jsDefaults.get("difficulty_std_floors").get(e.getKey()).asDouble(), 1e-9);
        }
        for (var e : ScoringDefaults.DIFFICULTY_FEATURE_WEIGHTS.entrySet()) {
            assertEquals(e.getValue(), jsDefaults.get("difficulty_feature_weights").get(e.getKey()).asDouble(), 1e-9);
        }

        // Scalar and status defaults match
        java.util.List<String> jsStatuses = new java.util.ArrayList<>();
        jsDefaults.get("beatmap_statuses").forEach(n -> jsStatuses.add(n.asString()));
        assertEquals(Mods.DEFAULT_BEATMAP_STATUSES, jsStatuses);
        assertEquals(backendDefaults.topWeight, jsDefaults.get("top_weight").asDouble(), 1e-9);
        assertEquals(backendDefaults.recentWeight, jsDefaults.get("recent_weight").asDouble(), 1e-9);
        assertEquals(backendDefaults.ppWeight, jsDefaults.get("pp_weight").asDouble(), 1e-9);
        assertEquals(backendDefaults.abilityTopWeight, jsDefaults.get("ability_top_weight").asDouble(), 1e-9);
        assertEquals(backendDefaults.abilityRecentWeight, jsDefaults.get("ability_recent_weight").asDouble(), 1e-9);
        assertEquals(backendDefaults.abilityPpWeight, jsDefaults.get("ability_pp_weight").asDouble(), 1e-9);
        assertEquals(backendDefaults.recencyHalfLifeDays, jsDefaults.get("recency_half_life_days").asDouble(), 1e-9);

        // Frontend default payload deserializes cleanly and passes backend validation
        RecommendationSettings parsed = JsonSupport.MAPPER.treeToValue(jsDefaults, RecommendationSettings.class);
        assertDoesNotThrow(parsed::normalizeAndValidate);
    }

    private static String extractJsConst(String src, String name) {
        Matcher m = Pattern.compile("const\\s+" + Pattern.quote(name) + "[^=;]*=\\s*([^;]*);").matcher(src);
        assertTrue(m.find(), name + " not found");
        return m.group(1).trim();
    }

    private static java.util.List<String> extractFirstStringList(String expr) {
        Matcher m = Pattern.compile("\"([^\"]*)\"").matcher(expr);
        java.util.List<String> out = new java.util.ArrayList<>();
        while (m.find()) out.add(m.group(1));
        return out;
    }

    private static Set<Set<String>> extractStringListSet(String expr) {
        Set<Set<String>> out = new HashSet<>();
        Matcher outer = Pattern.compile("\\[([^\\[\\]]*)]").matcher(expr);
        while (outer.find()) {
            Set<String> combo = new HashSet<>();
            Matcher inner = Pattern.compile("\"([^\"]*)\"").matcher(outer.group(1));
            while (inner.find()) combo.add(inner.group(1));
            if (!combo.isEmpty()) out.add(combo);
        }
        return out;
    }
}
