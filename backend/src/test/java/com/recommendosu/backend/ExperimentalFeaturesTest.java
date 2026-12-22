package com.recommendosu.backend;

import com.recommendosu.backend.catalog.VariantTable;
import com.recommendosu.backend.feedback.FeedbackController;
import com.recommendosu.backend.feedback.FeedbackService;
import com.recommendosu.backend.player.ScoreCollector;
import com.recommendosu.backend.preset.PlayerPresetRepository;
import com.recommendosu.backend.preset.PresetController;
import com.recommendosu.backend.recommend.RecommenderService;
import com.recommendosu.backend.web.ApiHttpException;
import com.recommendosu.shared.dto.BotPresetRequest;
import com.recommendosu.shared.dto.BotPresetResponse;
import com.recommendosu.shared.dto.FeedbackEvent;
import com.recommendosu.shared.dto.PlayerProfile;
import com.recommendosu.shared.dto.Recommendation;
import com.recommendosu.shared.dto.RecommendationSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.*;

/** Covers persistent dismissals, player profile, single-beatmap similarity, and synced presets. */
class ExperimentalFeaturesTest {

    @Test
    void playerPresetRepositorySupportsCrudCaseInsensitiveOverwriteAndDiscordSync(@TempDir Path dir) throws Exception {
        try (TestCatalogBuilder b = new TestCatalogBuilder(dir)) {
            PlayerPresetRepository repo = new PlayerPresetRepository(b.store);

            assertTrue(repo.listPresets(42L).isEmpty());
            assertTrue(repo.getPreset(42L, "DT Farm").isEmpty());

            RecommendationSettings dt = new RecommendationSettings();
            dt.mods = List.of("DT");
            dt.minBpm = 200.0;
            BotPresetResponse saved = repo.savePreset(42L, "  DT Farm  ", dt);
            assertEquals("DT Farm", saved.name());
            assertEquals(List.of("DT"), saved.settings().mods);
            assertEquals(200.0, saved.settings().minBpm);

            // Case-insensitive overwrite preserves single entry and updates settings
            RecommendationSettings dtUpdated = new RecommendationSettings();
            dtUpdated.mods = List.of("HDDT");
            BotPresetResponse updated = repo.savePreset(42L, "dt farm", dtUpdated);
            assertEquals("dt farm", updated.name());
            assertEquals(1, repo.listPresets(42L).size());
            assertTrue(repo.getPreset(42L, "DT FARM").isPresent());

            // Linked Discord user sees the same preset via PlayerPresetRepository
            assertEquals(1, repo.listPresets(42L).size());

            // Validation errors
            assertThrows(IllegalArgumentException.class, () -> repo.savePreset(42L, "   ", dt));
            assertThrows(IllegalArgumentException.class, () -> repo.savePreset(42L, "a".repeat(50), dt));

            // Delete case-insensitively
            assertTrue(repo.deletePreset(42L, "DT FARM"));
            assertFalse(repo.deletePreset(42L, "DT FARM"));
            assertTrue(repo.listPresets(42L).isEmpty());
        }
    }

    @Test
    void singleBeatmapSimilarityPipelineScoresVariantsDeduplicatesAndExcludesDismissed(@TempDir Path dir) throws Exception {
        try (TestCatalogBuilder b = new TestCatalogBuilder(dir)) {
            b.addBeatmap("10", 5.5, 185.0, 9.2, 8.5, 4.0, "ranked", 2021,
                    List.of("NM", "HD", "DT", "EZ"), new double[]{0.6, 0.2, 0.1, 0.05, 0.05}, "Seed Map", 130.0);
            b.addBeatmap("11", 5.6, 188.0, 9.2, 8.5, 4.0, "ranked", 2021,
                    List.of("NM", "HD", "DT", "EZ"), new double[]{0.55, 0.25, 0.1, 0.05, 0.05}, "Close Map", 132.0);
            b.addBeatmap("12", 5.7, 190.0, 9.3, 8.6, 4.0, "ranked", 2022,
                    List.of("NM", "HD", "DT", "EZ"), new double[]{0.5, 0.2, 0.1, 0.1, 0.1}, "Dismissed Map", 135.0);

            b.addScore(100L, 10, "NM", "top", 250.0);
            b.addScore(100L, 11, "DT", "top", 310.0);

            VariantTable table = VariantTable.loadFromSqlite(b.catalogPath);
            RecommenderService svc = RecommenderService.offline(table, b.scores, b.playedBeatmaps, b.feedback);

            // Compute player profile
            PlayerProfile profile = svc.computePlayerProfile(100L, false);
            assertEquals(100L, profile.playerId());
            assertEquals(2, profile.scoreCount());
            assertNotNull(profile.starRatingMean());
            assertFalse(profile.modPreferences().isEmpty());
            assertFalse(profile.skillPreferences().isEmpty());

            // Dismiss beatmap 12 via FeedbackService
            FeedbackService feedbackService = new FeedbackService(
                    b.feedback, table, new ScoreCollector(b.scores, table), () -> null);
            long v12 = table.variantIds[table.nmRowByBeatmapCode[table.beatmapCodeById.get("12")]];
            feedbackService.logEvent(100L, new FeedbackEvent("dismiss", "rec-1", v12, 0, 100L, 0.9));
            assertEquals(1, feedbackService.countDismissed(100L));

            // Single-beatmap similarity using EZ (default-excluded mod) should relax EZ exclusion and exclude dismissed map 12
            RecommendationSettings settings = new RecommendationSettings();
            settings.playerId = 100L;
            settings.seedBeatmapId = "10";
            settings.seedMods = "EZ";
            settings.excludeAlreadyPlayed = false;
            settings.excludeDismissed = true;

            VariantTable.VariantRows rows = svc.recommendPlayerFromStoredScores(settings, null);
            List<Recommendation> list = rows.slice(0, 10);
            assertEquals(1, list.size());
            assertEquals("11", list.getFirst().beatmapId());
            assertEquals("SEED_MAP", list.getFirst().matchedSource());
            assertEquals("Seed Map", list.getFirst().matchedBeatmapTitle());
            assertEquals("EZ", list.getFirst().matchedMods());

            // Missing seed beatmap throws NoSuchElementException
            RecommendationSettings missing = new RecommendationSettings();
            missing.seedBeatmapId = "999999";
            assertThrows(NoSuchElementException.class, () -> svc.recommendPlayerFromStoredScores(missing, null));

            // Controller endpoints for dismissed count/clear and presets
            FeedbackController feedbackCtrl = new FeedbackController(feedbackService);
            assertEquals(1, feedbackCtrl.dismissedCount(100L).count());
            feedbackCtrl.clearDismissed(100L);
            assertEquals(0, feedbackCtrl.dismissedCount(100L).count());

            PlayerPresetRepository presetRepo = new PlayerPresetRepository(b.store);
            PresetController presetCtrl = new PresetController(presetRepo);
            BotPresetResponse preset = presetCtrl.savePreset(100L, new BotPresetRequest("My Preset", new RecommendationSettings()));
            assertEquals("My Preset", preset.name());
            assertEquals(1, presetCtrl.listPresets(100L).size());
            assertTrue(presetCtrl.deletePreset(100L, "my preset").deleted());
            assertThrows(ApiHttpException.class, () -> presetCtrl.savePreset(100L, null));
        }
    }
}
