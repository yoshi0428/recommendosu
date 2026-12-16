/**
 * <b>Repository / Persistence layer (mutable SQLite {@code app.db}).</b>
 *
 * <p>Owns {@link com.recommendosu.backend.repository.SqliteStore} and focused {@code @Repository}
 * classes for player scores, played beatmaps, OAuth sessions/tokens, feedback events, and Discord links.
 *
 * <p><b>Dependencies:</b> lowest layer in the backend; contains SQL and schema management only,
 * with no dependency on {@code controller} or {@code core}.
 */
package com.recommendosu.backend.repository;
