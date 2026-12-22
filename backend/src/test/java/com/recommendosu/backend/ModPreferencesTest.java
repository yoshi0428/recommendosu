package com.recommendosu.backend;

import com.recommendosu.backend.recommend.ModPreferences;
import com.recommendosu.backend.player.ScoreRepository;
import com.recommendosu.shared.Mods;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Mirrors {@code tests/test_mod_preferences.py}.
 */
class ModPreferencesTest {

    @Test
    void canonicalizeModsHandlesOrderNightcoreIdempotencyAndRejectsUnknown() {
        assertEquals("NM", Mods.canonicalizeMods(""));
        assertEquals("NM", Mods.canonicalizeMods((String) null));
        assertEquals("HDDT", Mods.canonicalizeMods("DTHD"));
        assertEquals("HDDT", Mods.canonicalizeMods("HD,NC"));
        assertEquals("HDDT", Mods.canonicalizeMods(List.of("DT", "HD")));
        assertEquals("HDHR", Mods.canonicalizeMods("HR,HD"));
        assertEquals("HDHR10KSV2", Mods.canonicalizeMods("SV2,10K,HR,HD"));
        assertEquals("HDDT", Mods.canonicalizeMods(Mods.canonicalizeMods("NC,HD")));
        assertThrows(IllegalArgumentException.class, () -> Mods.canonicalizeMods("ZZ"));
    }

    @Test
    void scoreWeightBySourcePpSqrtAndInvalidPp() {
        double topNoPp = ModPreferences.getScoreWeight("top", null, 3.0, 1.0, 0.25);
        double recentNoPp = ModPreferences.getScoreWeight("recent", null, 3.0, 1.0, 0.25);
        double bothNoPp = ModPreferences.getScoreWeight("top,recent", null, 3.0, 1.0, 0.25);
        assertEquals(3.0, topNoPp, 1e-9);
        assertEquals(1.0, recentNoPp, 1e-9);
        assertEquals(3.0, bothNoPp, 1e-9);

        double withPp = ModPreferences.getScoreWeight("top", 400.0, 3.0, 1.0, 0.25);
        assertEquals(3.0 * (1.0 + 0.25 * 20.0 / 10.0), withPp, 1e-9);

        assertEquals(3.0, ModPreferences.getScoreWeight("top", 0.0, 3.0, 1.0, 0.25), 1e-9);
        assertEquals(3.0, ModPreferences.getScoreWeight("top", -50.0, 3.0, 1.0, 0.25), 1e-9);
        assertEquals(3.0, ModPreferences.getScoreWeight("top", Double.NaN, 3.0, 1.0, 0.25), 1e-9);
    }

    @Test
    void normalizeScalesFavoriteToOneAndHandlesEmptyOrZero() {
        Map<String, Double> norm = ModPreferences.normalizeModPreferences(Map.of("HDDT", 10.0, "NM", 2.0));
        assertEquals(1.0, norm.get("HDDT"), 1e-9);
        assertTrue(norm.get("NM") > 0.0 && norm.get("NM") < 1.0);

        assertTrue(ModPreferences.normalizeModPreferences(Map.of()).isEmpty());
        Map<String, Double> zeros = ModPreferences.normalizeModPreferences(Map.of("NM", 0.0));
        assertEquals(0.0, zeros.get("NM"), 1e-9);
    }

    @Test
    void getPreferredModsAndMinPreferenceFilter() {
        List<ScoreRepository.PlayerScore> scores = List.of(
                new ScoreRepository.PlayerScore("1", "HD,DT", "top", 400.0, "2026-10-01T00:00:00Z", "S"),
                new ScoreRepository.PlayerScore("2", "HD,NC", "top", 380.0, "2026-10-01T00:00:00Z", "S"),
                new ScoreRepository.PlayerScore("3", "", "recent", 50.0, "2026-10-01T00:00:00Z", "A")
        );
        Map<String, Double> all = ModPreferences.getPreferredMods(100L, scores, 3.0, 1.0, 0.25);
        assertEquals(1.0, all.get("HDDT"), 1e-9);
        assertTrue(all.containsKey("NM"));

        Map<String, Double> filtered = ModPreferences.getPreferredMods(100L, scores, 3.0, 1.0, 0.25, 0.8);
        assertEquals(Set.of("HDDT"), filtered.keySet());
    }
}
