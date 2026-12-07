package com.recommendosu.backend;

import com.recommendosu.backend.changelog.ChangelogService;
import com.recommendosu.backend.core.ContentSimilarity;
import com.recommendosu.backend.core.RecommenderService;
import com.recommendosu.backend.core.VariantTable;
import com.recommendosu.shared.dto.ChangelogEntry;
import com.recommendosu.shared.dto.RecommendationSettings;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Catalog read-only mode, app.db pragmas, .jcache round-trip/invalidation, and changelog loading. */
class DatabaseCatalogCacheAndChangelogTest {

    @TempDir Path tempDir;

    @Test
    void readOnlyCatalogCannotWriteAndAppDbUsesWalAndForeignKeys() throws Exception {
        try (TestCatalogBuilder db = TestCatalogBuilder.createSeeded(tempDir)) {
            String roUrl = "jdbc:sqlite:file:" + db.catalogPath.toAbsolutePath() + "?mode=ro";
            try (Connection ro = DriverManager.getConnection(roUrl); Statement st = ro.createStatement()) {
                assertThrows(SQLException.class, () -> st.executeUpdate("DELETE FROM beatmaps WHERE beatmap_id = '1'"));
            }
            assertEquals("wal", db.store.queryOne("PRAGMA journal_mode", rs -> rs.getString(1).toLowerCase()).orElseThrow());
            assertEquals(1, db.store.queryOne("PRAGMA foreign_keys", rs -> rs.getInt(1)).orElseThrow());
        }
    }

    @Test
    void variantTableDiskCacheRoundTripInvalidationAndDisabledMode() throws Exception {
        try (TestCatalogBuilder db = TestCatalogBuilder.createSeeded(tempDir)) {
            Path cacheFile = VariantTable.cachePathFor(db.catalogPath);
            assertFalse(Files.exists(cacheFile));

            assertFalse(VariantTable.loadCached(db.catalogPath, false).loadedFromCache);
            assertFalse(Files.exists(cacheFile));

            VariantTable cold = VariantTable.loadCached(db.catalogPath, true);
            assertFalse(cold.loadedFromCache);
            assertTrue(Files.isRegularFile(cacheFile));

            VariantTable warm = VariantTable.loadCached(db.catalogPath, true);
            assertTrue(warm.loadedFromCache);
            assertEquals(cold.rowCount, warm.rowCount);
            assertEquals(cold.beatmapCount, warm.beatmapCount);
            for (int r = 0; r < cold.rowCount; r++) {
                assertEquals(cold.variantId(r), warm.variantId(r));
                assertEquals(cold.hpDrain(r), warm.hpDrain(r));
                assertEquals(cold.circleSize(r), warm.circleSize(r));
                assertEquals(cold.od(r), warm.od(r));
                assertEquals(cold.ar(r), warm.ar(r));
                assertEquals(cold.bpm(r), warm.bpm(r));
                assertEquals(cold.lengthSeconds(r), warm.lengthSeconds(r));
                assertEquals(cold.ppAim(r), warm.ppAim(r));
                assertEquals(cold.ppSpeed(r), warm.ppSpeed(r));
                assertEquals(cold.ppAcc(r), warm.ppAcc(r));
                assertEquals(cold.ppFlashlight(r), warm.ppFlashlight(r));
            }
            assertArrayEquals(cold.beatmapCodes, warm.beatmapCodes);
            assertArrayEquals(cold.beatmapsetCodes, warm.beatmapsetCodes);
            assertArrayEquals(cold.modCodes, warm.modCodes);
            assertArrayEquals(cold.statusCodes, warm.statusCodes);
            assertArrayEquals(cold.year, warm.year);
            assertArrayEquals(cold.starRating, warm.starRating);
            assertArrayEquals(cold.pp, warm.pp);
            assertArrayEquals(cold.maxCombo, warm.maxCombo);
            assertArrayEquals(cold.objectCount, warm.objectCount);
            for (int i = 0; i < cold.beatmapCount; i++) {
                assertEquals(cold.beatmapId(i), warm.beatmapId(i));
            }
            assertArrayEquals(cold.titles, warm.titles);
            assertArrayEquals(cold.artists, warm.artists);
            assertArrayEquals(cold.nmRowByBeatmapCode, warm.nmRowByBeatmapCode);
            assertArrayEquals(cold.hasNmPrediction, warm.hasNmPrediction);
            assertArrayEquals(cold.hasCompleteNmPrediction, warm.hasCompleteNmPrediction);
            assertArrayEquals(cold.nmPredictions, warm.nmPredictions);
            ContentSimilarity.ReferenceScaling s1 = cold.referenceScaling(), s2 = warm.referenceScaling();
            assertArrayEquals(s1.means(), s2.means(), 1e-12);
            assertArrayEquals(s1.stds(), s2.stds(), 1e-12);
            assertArrayEquals(cold.searchIndex().matchMask("classic"), warm.searchIndex().matchMask("classic"));

            Files.setLastModifiedTime(db.catalogPath, FileTime.from(Instant.now().plusSeconds(10)));
            assertFalse(VariantTable.loadCached(db.catalogPath, true).loadedFromCache);
            assertTrue(VariantTable.loadCached(db.catalogPath, true).loadedFromCache);
        }
    }

    @Test
    void splitCatalogAndAppDbEndToEnd() throws Exception {
        try (TestCatalogBuilder db = TestCatalogBuilder.createSeeded(tempDir)) {
            RecommenderService service = RecommenderService.offline(db.loadTable(), db.scores, db.playedBeatmaps);
            RecommendationSettings settings = new RecommendationSettings();
            settings.playerId = TestCatalogBuilder.PLAYER_ID;
            settings.minStars = 0.0;

            VariantTable.VariantRows rows = service.recommendPlayerFromStoredScores(settings, null);
            assertTrue(rows.size() > 0);
            assertTrue(rows.slice(0, 100).stream().noneMatch(r -> r.beatmapId().equals("1")));
        }
    }

    @Test
    void changelogReturnsNewestFirstReloadsOnEachCallAndRejectsBadEntries() throws Exception {
        Path clPath = tempDir.resolve("changelog.json");
        Files.writeString(clPath, """
                [
                  {"date": "2026-09-01", "title": "First", "changes": ["A"]},
                  {"date": "2026-12-01", "title": "Latest", "changes": ["B"]}
                ]""");
        ChangelogService service = new ChangelogService(clPath);
        List<ChangelogEntry> entries = service.readChangelog();
        assertEquals(List.of("Latest", "First"), entries.stream().map(ChangelogEntry::title).toList());

        Files.writeString(clPath, "[{\"date\": \"2027-01-01\", \"title\": \"Added Live\", \"changes\": [\"C\"]}]");
        assertEquals("Added Live", service.readChangelog().getFirst().title());

        Files.writeString(clPath, "[{\"date\": \"not-a-date\", \"title\": \"Bad\", \"changes\": []}]");
        assertThrows(Exception.class, service::readChangelog);
        Files.writeString(clPath, "[{\"date\": \"2026-12-01\", \"changes\": [\"Missing title\"]}]");
        assertThrows(IllegalArgumentException.class, service::readChangelog);
    }

    @Test
    void repoChangelogIsValidAndNewestFirst() throws Exception {
        Path repoChangelog = Path.of("../catalog/changelog.json").toAbsolutePath().normalize();
        Assumptions.assumeTrue(Files.isRegularFile(repoChangelog), "Repo changelog.json not found");
        List<ChangelogEntry> entries = new ChangelogService(repoChangelog).readChangelog();
        assertFalse(entries.isEmpty());
        for (int i = 1; i < entries.size(); i++) {
            assertTrue(entries.get(i - 1).date().compareTo(entries.get(i).date()) >= 0);
        }
    }
}
