package com.recommendosu.backend.config;

import com.recommendosu.backend.recommend.ResultCache;
import com.recommendosu.backend.catalog.VariantTable;
import com.recommendosu.backend.persistence.SqliteStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.sql.SQLException;

/**
 * Factory beans for file-backed storage ({@link SqliteStore}, {@link VariantTable}) and
 * in-memory caching ({@link ResultCache}).
 * Other services and repositories are discovered automatically via {@code @Service}/{@code @Repository}.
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

    /**
     * Creates the in-memory recommendation result cache with the default 30-minute idle TTL
     * and configurable global LRU byte budget (default 512 MB).
     *
     * @param maxBytes global heap byte budget before LRU eviction
     * @return {@link ResultCache} instance
     */
    @Bean
    public ResultCache resultCache(
            @Value("${recommendosu.result-cache-max-bytes:536870912}") long maxBytes
    ) {
        return new ResultCache(maxBytes);
    }
}
