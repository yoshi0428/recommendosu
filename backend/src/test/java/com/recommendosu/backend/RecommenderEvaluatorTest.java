package com.recommendosu.backend;

import com.recommendosu.backend.recommend.RecommenderEvaluator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RecommenderEvaluatorTest {

    @Test
    void evaluatesTemporalHoldoutAndWritesJsonReport(@TempDir Path tmp) throws Exception {
        Path outJson = tmp.resolve("eval.json");
        try (TestCatalogBuilder env = new TestCatalogBuilder(tmp)) {
            for (int id = 1; id <= 12; id++) {
                env.addBeatmap(id, 5.0 + id * 0.12, 175.0 + id * 2.0);
            }
            Instant base = Instant.parse("2026-01-01T00:00:00Z");
            for (int i = 1; i <= 8; i++) {
                env.addScore(1L, String.valueOf(i), "NM", "top",
                        250.0 + i * 10.0, base.plus(i, ChronoUnit.DAYS).toString(), "S");
            }

            String[] cliArgs = {
                    "--db", env.catalogPath.toString(),
                    "--app-db", tmp.resolve("app.db").toString(),
                    "--out", outJson.toString(),
                    "--min-scores", "5",
                    "--train-frac", "0.60",
                    "--no-cache"
            };
            RecommenderEvaluator.RunConfig cfg = RecommenderEvaluator.parseArgs(cliArgs);
            assertEquals(5, cfg.minTopScores());
            assertEquals(0.60, cfg.trainFraction(), 1e-9);
            assertFalse(cfg.useCache());

            Map<String, Object> report = RecommenderEvaluator.evaluate(cfg);
            assertTrue(report.containsKey("meta"));
            assertTrue(report.containsKey("protocol_a"));
            assertTrue(report.containsKey("protocol_b"));
            assertTrue(report.containsKey("sr_window_sweep"));
            assertTrue(report.containsKey("paired_tests"));

            @SuppressWarnings("unchecked")
            Map<String, Object> meta = (Map<String, Object>) report.get("meta");
            assertEquals(1, meta.get("players_evaluated"));

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> protoA = (List<Map<String, Object>>) report.get("protocol_a");
            assertEquals(10, protoA.size());

            RecommenderEvaluator.main(cliArgs);
            assertTrue(Files.isRegularFile(outJson));
            assertTrue(Files.size(outJson) > 200);
        }
    }

    @Test
    void parseArgsRejectsUnknownFlag() {
        String[] badArgs = {"--unknown-flag", "123"};
        assertThrows(IllegalArgumentException.class, () -> RecommenderEvaluator.parseArgs(badArgs));
    }
}
