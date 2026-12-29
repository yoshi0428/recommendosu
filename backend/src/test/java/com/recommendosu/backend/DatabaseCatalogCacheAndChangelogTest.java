package com.recommendosu.backend;

import com.recommendosu.backend.system.ChangelogService;
import com.recommendosu.backend.recommend.ContentSimilarity;
import com.recommendosu.backend.recommend.RecommenderService;
import com.recommendosu.backend.catalog.VariantTable;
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
            assertVariantTablesEqual(cold, warm);

            Files.setLastModifiedTime(db.catalogPath, FileTime.from(Instant.now().plusSeconds(10)));
            assertFalse(VariantTable.loadCached(db.catalogPath, true).loadedFromCache);
            assertTrue(VariantTable.loadCached(db.catalogPath, true).loadedFromCache);
        }
    }

    private static void assertVariantTablesEqual(VariantTable cold, VariantTable warm) {
        assertEquals(cold.rowCount, warm.rowCount);
        assertEquals(cold.beatmapCount, warm.beatmapCount);
        assertArrayEquals(cold.variantIds, warm.variantIds);
        assertEquals(cold.uniformStride, warm.uniformStride);
        for (int r = 0; r < cold.rowCount; r++) {
            assertEquals(cold.beatmapCode(r), warm.beatmapCode(r));
            assertEquals(cold.ppFlashlightAt(r), warm.ppFlashlightAt(r));
        }
        assertArrayEquals(cold.beatmapsetCodes, warm.beatmapsetCodes);
        assertArrayEquals(cold.modCodes, warm.modCodes);
        assertArrayEquals(cold.statusCodes, warm.statusCodes);
        assertArrayEquals(cold.year, warm.year);
        assertArrayEquals(cold.starRating, warm.starRating);
        assertArrayEquals(cold.pp, warm.pp);
        assertArrayEquals(cold.maxCombo, warm.maxCombo);
        assertArrayEquals(cold.objectCount, warm.objectCount);
        assertArrayEquals(cold.baseHpDrain, warm.baseHpDrain);
        assertArrayEquals(cold.baseCircleSize, warm.baseCircleSize);
        assertArrayEquals(cold.baseOd, warm.baseOd);
        assertArrayEquals(cold.baseAr, warm.baseAr);
        assertArrayEquals(cold.baseBpm, warm.baseBpm);
        assertArrayEquals(cold.baseLengthSeconds, warm.baseLengthSeconds);
        assertArrayEquals(cold.beatmapIdInts, warm.beatmapIdInts);
        for (int b = 0; b < cold.beatmapCount; b++) {
            assertEquals(cold.beatmapId(b), warm.beatmapId(b));
            assertEquals(cold.title(b), warm.title(b));
            assertEquals(cold.artist(b), warm.artist(b));
            assertEquals(cold.creator(b), warm.creator(b));
            assertEquals(cold.version(b), warm.version(b));
        }
        assertArrayEquals(cold.nmRowByBeatmapCode, warm.nmRowByBeatmapCode);
        assertArrayEquals(cold.hasNmPrediction, warm.hasNmPrediction);
        assertArrayEquals(cold.hasCompleteNmPrediction, warm.hasCompleteNmPrediction);
        assertArrayEquals(cold.nmPredictions, warm.nmPredictions);
        ContentSimilarity.ReferenceScaling s1 = cold.referenceScaling();
        ContentSimilarity.ReferenceScaling s2 = warm.referenceScaling();
        assertArrayEquals(s1.means(), s2.means(), 1e-12);
        assertArrayEquals(s1.stds(), s2.stds(), 1e-12);
        assertArrayEquals(cold.searchIndex().matchMask("classic"), warm.searchIndex().matchMask("classic"));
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
    void changelogReturnsNewestFirstReloadsOnEachCallExtractsSummaryAndRejectsBadEntries() throws Exception {
        Path clPath = tempDir.resolve("changelog.md");
        Files.writeString(clPath, """
                # Changelog

                ## 2026-09-01: First

                First paragraph.

                ## 2026-12-01 - Latest

                <!-- discord
                Short Discord teaser.
                -->

                ### Details

                - Full bullet A
                - Full bullet B
                """);
        ChangelogService service = new ChangelogService(clPath);
        List<ChangelogEntry> entries = service.readChangelog();
        assertEquals(List.of("Latest", "First"), entries.stream().map(ChangelogEntry::title).toList());
        assertEquals("Short Discord teaser.", entries.getFirst().summary());
        assertTrue(entries.getFirst().body().contains("### Details"));
        assertFalse(entries.getFirst().body().contains("Short Discord teaser."));
        assertNull(entries.get(1).summary());

        Files.writeString(clPath, "## 2027-01-01: Added Live\n\nLive update.");
        assertEquals("Added Live", service.readChangelog().getFirst().title());

        Files.writeString(clPath, "## not-a-date: Bad\n\nBody.");
        assertThrows(Exception.class, service::readChangelog);
        Files.writeString(clPath, "## 2026-12-01\n\nMissing title.");
        assertThrows(IllegalArgumentException.class, service::readChangelog);
    }

    @Test
    void repoChangelogIsValidAndNewestFirst() throws Exception {
        Path repoChangelog = Path.of("../catalog/changelog.md").toAbsolutePath().normalize();
        Assumptions.assumeTrue(Files.isRegularFile(repoChangelog), "Repo changelog.md not found");
        List<ChangelogEntry> entries = new ChangelogService(repoChangelog).readChangelog();
        assertFalse(entries.isEmpty());
        for (int i = 1; i < entries.size(); i++) {
            assertTrue(entries.get(i - 1).date().compareTo(entries.get(i).date()) >= 0);
        }
    }

    @Test
    void modScaledStatsMatchExactOsuFormulasAcrossMods() throws Exception {
        try (TestCatalogBuilder db = new TestCatalogBuilder(tempDir)) {
            List<String> mods = List.of("NM", "HR", "EZ", "DT", "HT", "HDHRDT", "EZHT");
            db.addBeatmap("500", 5.0, 200.0, 9.0, 8.0, 4.0, "ranked", 2020, mods, null, "High AR", 120.0);
            db.addBeatmap("501", 2.5, 160.0, 4.0, 4.0, 3.0, "ranked", 2012, mods, null, "Low AR", 90.0);
            VariantTable table = db.loadTable();

            int bmHigh = table.beatmapCodeOf("500");
            int bmLow = table.beatmapCodeOf("501");

            int rowHr = table.findVariantRow(bmHigh, "HR");
            int modHr = Byte.toUnsignedInt(table.modCodes[rowHr]);
            assertEquals(10.0f, table.arAt(rowHr), 1e-5f);
            assertEquals(10.0f, table.odAt(rowHr), 1e-5f);
            assertEquals(5.2f, table.circleSizeFor(bmHigh, modHr), 1e-5f);
            assertEquals(7.0f, table.hpDrainFor(bmHigh, modHr), 1e-5f);
            assertEquals(200.0f, table.bpmAt(rowHr), 1e-5f);
            assertEquals(120.0f, table.lengthSecondsFor(bmHigh, modHr), 1e-5f);

            int rowDt = table.findVariantRow(bmHigh, "DT");
            int modDt = Byte.toUnsignedInt(table.modCodes[rowDt]);
            // AR 9 -> 600ms / 1.5 = 400ms -> 5 + (1200 - 400) / 150 = 10.333333
            assertEquals(10.333333f, table.arAt(rowDt), 1e-4f);
            // OD 8 -> (79.5 - 48) / 1.5 = 21ms -> (79.5 - 21) / 6 = 9.75
            assertEquals(9.75f, table.odAt(rowDt), 1e-5f);
            assertEquals(300.0f, table.bpmAt(rowDt), 1e-5f);
            assertEquals(80.0f, table.lengthSecondsFor(bmHigh, modDt), 1e-5f);

            int rowHdHrDt = table.findVariantRow(bmHigh, "HDHRDT");
            assertEquals(11.0f, table.arAt(rowHdHrDt), 1e-5f);
            assertEquals(11.0f, table.odAt(rowHdHrDt), 1e-5f);

            int rowLowDt = table.findVariantRow(bmLow, "DT");
            // AR 4 -> 1320ms / 1.5 = 880ms -> 5 + (1200 - 880) / 150 = 7.133333
            assertEquals(7.133333f, table.arAt(rowLowDt), 1e-4f);

            int rowEzHt = table.findVariantRow(bmHigh, "EZHT");
            int modEzHt = Byte.toUnsignedInt(table.modCodes[rowEzHt]);
            assertEquals(2.0f, table.circleSizeFor(bmHigh, modEzHt), 1e-5f);
            assertEquals(2.5f, table.hpDrainFor(bmHigh, modEzHt), 1e-5f);
            assertEquals(150.0f, table.bpmAt(rowEzHt), 1e-5f);
            assertEquals(160.0f, table.lengthSecondsFor(bmHigh, modEzHt), 1e-5f);
            // AR 4.5 -> 1260ms / 0.75 = 1680ms -> (1800 - 1680) / 120 = 1.0
            assertEquals(1.0f, table.arAt(rowEzHt), 1e-5f);
        }
    }

    @Test
    void benchmarkRunnerScalesTableAndRunsEndToEnd() throws Exception {
        try (TestCatalogBuilder db = TestCatalogBuilder.createSeeded(tempDir)) {
            VariantTable base = db.loadTable();
            VariantTable scaled = com.recommendosu.backend.catalog.VariantTableScaler.scale(base, 3, null);
            assertEquals(base.rowCount * 3, scaled.rowCount);
            assertEquals(base.beatmapCount * 3, scaled.beatmapCount);
            assertEquals(base.beatmapId(0), scaled.beatmapId(0));

            String input = String.join("\n",
                    db.catalogPath.toString(),
                    tempDir.resolve("app.db").toString(),
                    "not-a-number",
                    "2",
                    "none",
                    "2",
                    "y") + "\n";
            var cfg = BenchmarkRunner.promptConfig(new java.io.BufferedReader(new java.io.StringReader(input)));
            assertEquals(2, cfg.scale());
            assertEquals(2, cfg.concurrency());
            assertTrue(cfg.testJcache());
            assertNull(cfg.stateDbPath());
            BenchmarkRunner.run(cfg);
        }
    }
}
