package com.recommendosu.backend.catalog;

import com.recommendosu.backend.config.RecommendOsuProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.sqlite.SQLiteConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.temporal.ChronoUnit;

/**
 * Reads lightweight catalog-level metadata (such as the latest beatmap status sync timestamp)
 * once at startup from {@code recommender.db}, falling back to the DB file's modification time.
 */
@Service
public class CatalogMetadataService {
    private static final Logger log = LoggerFactory.getLogger(CatalogMetadataService.class);

    private final String statusSyncedAt;

    @Autowired
    public CatalogMetadataService(RecommendOsuProperties props) {
        this(readStatusSyncedAt(props.dbFile()));
    }

    public CatalogMetadataService(String statusSyncedAt) {
        this.statusSyncedAt = statusSyncedAt;
    }

    /** Returns the ISO-8601 UTC timestamp when beatmap statuses were last synced, or {@code null} if unknown. */
    public String statusSyncedAt() {
        return statusSyncedAt;
    }

    static String readStatusSyncedAt(Path dbPath) {
        if (dbPath == null || !Files.isRegularFile(dbPath)) {
            return null;
        }
        String fromTable = readMetadataKey(dbPath, "status_synced_at");
        if (fromTable != null && !fromTable.isBlank()) {
            return fromTable.trim();
        }
        try {
            return Files.getLastModifiedTime(dbPath).toInstant().truncatedTo(ChronoUnit.SECONDS).toString();
        } catch (IOException e) {
            log.warn("Could not read mtime for catalog DB {}: {}", dbPath, e.getMessage());
            return null;
        }
    }

    private static String readMetadataKey(Path dbPath, String key) {
        SQLiteConfig cfg = new SQLiteConfig();
        cfg.setReadOnly(true);
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath().normalize(), cfg.toProperties());
             PreparedStatement stmt = conn.prepareStatement("SELECT value FROM catalog_metadata WHERE key = ?")) {
            stmt.setString(1, key);
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException _) {
            // Older catalog DBs without catalog_metadata cleanly fall back to file mtime.
            return null;
        }
    }
}
