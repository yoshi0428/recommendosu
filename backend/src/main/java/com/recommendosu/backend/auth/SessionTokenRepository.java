package com.recommendosu.backend.auth;

import com.recommendosu.backend.persistence.SqliteStore;

import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * Persistence for browser sessions, OAuth CSRF states, and per-session osu! OAuth tokens.
 */
@Repository
public class SessionTokenRepository {
    /** Lifetime of one-time OAuth CSRF state tokens (10 minutes). */
    public static final Duration STATE_EXPIRATION = Duration.ofMinutes(10);
    /** Lifetime of browser session cookies and database session rows (30 days). */
    public static final Duration SESSION_EXPIRATION = Duration.ofDays(30);
    private static final int SESSION_TOKEN_BYTES = 32;

    private final SqliteStore store;

    /**
     * Creates the session and token repository.
     *
     * @param store backing {@code app.db} SQLite store
     */
    public SessionTokenRepository(SqliteStore store) {
        this.store = store;
    }

    /**
     * Stored browser session row.
     *
     * @param sessionId opaque random session token
     * @param playerId authenticated osu! numeric user ID
     * @param createdAt session creation timestamp
     * @param expiresAt session expiration timestamp
     */
    public record Session(String sessionId, long playerId, Instant createdAt, Instant expiresAt) {}

    /**
     * Stored osu! OAuth2 token pair bound to a browser session.
     *
     * @param sessionId owning browser session token
     * @param playerId osu! numeric user ID
     * @param accessToken current osu! bearer access token
     * @param refreshToken osu! refresh token
     * @param expiresAt timestamp when {@code accessToken} expires
     */
    public record OAuthTokens(
            String sessionId,
            long playerId,
            String accessToken,
            String refreshToken,
            Instant expiresAt
    ) {}

    /**
     * Persists a newly generated OAuth CSRF state token while opportunistically pruning expired states.
     *
     * @param state random CSRF state string
     * @throws SqliteStore.StoreException on SQL failure
     */
    public void storeState(String state) {
        Instant now = Instant.now();
        store.inTransaction(conn -> {
            SqliteStore.execute(conn, "DELETE FROM oauth_states WHERE created_at < ?",
                    SqliteStore.toEpochSeconds(now.minus(STATE_EXPIRATION)));
            SqliteStore.execute(conn, "INSERT INTO oauth_states (state, created_at) VALUES (?, ?)",
                    state, SqliteStore.toEpochSeconds(now));
        });
    }

    /**
     * Atomically consumes a one-time OAuth CSRF state token if it exists and has not expired.
     *
     * @param state CSRF state received in the OAuth callback
     * @return {@code true} if the state was valid and consumed; {@code false} if unknown, expired, or already used
     * @throws SqliteStore.StoreException on SQL failure
     */
    public boolean consumeState(String state) {
        return store.execute("DELETE FROM oauth_states WHERE state = ? AND created_at >= ?",
                state, SqliteStore.toEpochSeconds(Instant.now().minus(STATE_EXPIRATION))) == 1;
    }

    /**
     * Creates a new 30-day session for {@code playerId} while opportunistically pruning expired sessions
     * (and their cascaded {@code oauth_tokens} rows).
     *
     * @param playerId osu! numeric user ID
     * @return newly generated opaque session ID
     * @throws SqliteStore.StoreException on SQL failure
     */
    public String createSession(long playerId) {
        String sessionId = SqliteStore.randomUrlSafeToken(SESSION_TOKEN_BYTES);
        Instant now = Instant.now();
        double nowSec = SqliteStore.toEpochSeconds(now);
        store.inTransaction(conn -> {
            SqliteStore.execute(conn, "DELETE FROM sessions WHERE expires_at <= ?", nowSec);
            SqliteStore.execute(conn, "INSERT INTO sessions (session_id, player_id, created_at, expires_at) VALUES (?, ?, ?, ?)",
                    sessionId, playerId, nowSec, SqliteStore.toEpochSeconds(now.plus(SESSION_EXPIRATION)));
        });
        return sessionId;
    }

    /**
     * Looks up a session by ID, deleting and rejecting it if expired.
     *
     * @param sessionId opaque session cookie value
     * @return active {@link Session}, or {@link Optional#empty()} if absent or expired
     * @throws SqliteStore.StoreException on SQL failure
     */
    public Optional<Session> getSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        Optional<Session> found = store.queryOne(
                "SELECT session_id, player_id, created_at, expires_at FROM sessions WHERE session_id = ?",
                rs -> new Session(rs.getString(1), rs.getLong(2),
                        SqliteStore.fromEpochSeconds(rs.getDouble(3)),
                        SqliteStore.fromEpochSeconds(rs.getDouble(4))),
                sessionId);
        if (found.isPresent() && !found.get().expiresAt().isAfter(Instant.now())) {
            deleteSession(sessionId);
            return Optional.empty();
        }
        return found;
    }

    /**
     * Deletes a session (cascading to {@code oauth_tokens} via SQLite foreign-key {@code ON DELETE CASCADE}).
     *
     * @param sessionId session ID to delete (blank or {@code null} is a no-op)
     * @throws SqliteStore.StoreException on SQL failure
     */
    public void deleteSession(String sessionId) {
        if (sessionId != null && !sessionId.isBlank()) {
            store.execute("DELETE FROM sessions WHERE session_id = ?", sessionId);
        }
    }

    /**
     * Convenience lookup returning only the osu! player ID for an active session.
     *
     * @param sessionId opaque session cookie value
     * @return authenticated player ID, or {@link Optional#empty()} if invalid or expired
     */
    public Optional<Long> getSessionPlayerId(String sessionId) {
        return getSession(sessionId).map(Session::playerId);
    }

    /**
     * Inserts or replaces the OAuth access and refresh tokens for a session.
     *
     * @param sessionId owning session ID
     * @param playerId osu! numeric user ID
     * @param accessToken osu! bearer access token
     * @param refreshToken osu! refresh token
     * @param expiresIn duration until {@code accessToken} expires
     * @throws SqliteStore.StoreException on SQL failure
     */
    public void storeTokens(String sessionId, long playerId, String accessToken, String refreshToken, Duration expiresIn) {
        Instant now = Instant.now();
        double nowSec = SqliteStore.toEpochSeconds(now);
        store.execute("""
                INSERT INTO oauth_tokens (session_id, player_id, access_token, refresh_token, expires_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(session_id) DO UPDATE SET
                    access_token = excluded.access_token,
                    refresh_token = excluded.refresh_token,
                    expires_at = excluded.expires_at,
                    updated_at = excluded.updated_at
                """, sessionId, playerId, accessToken, refreshToken,
                SqliteStore.toEpochSeconds(now.plus(expiresIn)), nowSec, nowSec);
    }

    /**
     * Fetches the stored OAuth tokens for {@code sessionId}.
     *
     * @param sessionId owning session ID
     * @return stored {@link OAuthTokens}, or {@link Optional#empty()} if not found
     * @throws SqliteStore.StoreException on SQL failure
     */
    public Optional<OAuthTokens> getTokens(String sessionId) {
        return store.queryOne(
                "SELECT session_id, player_id, access_token, refresh_token, expires_at FROM oauth_tokens WHERE session_id = ?",
                rs -> new OAuthTokens(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                        SqliteStore.fromEpochSeconds(rs.getDouble(5))),
                sessionId);
    }

    /**
     * Updates rotated OAuth tokens after a successful refresh grant.
     *
     * @param sessionId owning session ID
     * @param accessToken refreshed access token
     * @param refreshToken rotated (or preserved) refresh token
     * @param expiresIn duration until the refreshed access token expires
     * @throws SqliteStore.StoreException on SQL failure
     */
    public void updateTokens(String sessionId, String accessToken, String refreshToken, Duration expiresIn) {
        Instant now = Instant.now();
        store.execute("UPDATE oauth_tokens SET access_token = ?, refresh_token = ?, expires_at = ?, updated_at = ? WHERE session_id = ?",
                accessToken, refreshToken, SqliteStore.toEpochSeconds(now.plus(expiresIn)),
                SqliteStore.toEpochSeconds(now), sessionId);
    }
}
