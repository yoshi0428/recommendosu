package com.recommendosu.backend.config;

import com.recommendosu.backend.core.VariantTable;
import com.recommendosu.backend.repository.SqliteStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.sql.SQLException;

/**
 * Factory beans for file-backed storage ({@link SqliteStore} and {@link VariantTable}).
 * All services and repositories are discovered automatically via {@code @Service}/{@code @Repository}.
 */
@Configuration
public class BackendBeansConfig {
    private static final Logger log = LoggerFactory.getLogger(BackendBeansConfig.class);

    /**
     * Creates and initializes the mutable runtime SQLite database ({@code app.db}) in WAL mode.
     *
     * @param props application properties specifying {@code app-db-path}
     * @return initialized {@link SqliteStore} instance
     */
    @Bean
    public SqliteStore sqliteStore(RecommendOsuProperties props) {
        SqliteStore store = new SqliteStore(props.appDbFile());
        store.initialize();
        return store;
    }

    /**
     * Loads the immutable beatmap variant catalog into memory, using the native-endian
     * {@code .jcache} sidecar when enabled and up to date.
     *
     * @param props application properties specifying {@code db-path} and {@code variant-table-cache}
     * @return loaded {@link VariantTable} catalog
     * @throws SQLException if SQLite fallback loading fails
     */
    @Bean
    public VariantTable variantTable(RecommendOsuProperties props) throws SQLException {
        log.info("Loading catalog from {} (binary cache enabled={})", props.dbFile(), props.isVariantTableCacheEnabled());
        return VariantTable.loadCached(props.dbFile(), props.isVariantTableCacheEnabled());
    }
}
