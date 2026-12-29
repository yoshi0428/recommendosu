package com.recommendosu.backend.auth;

import com.recommendosu.backend.persistence.SqliteStore;

import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/** Persistence for browser sessions, OAuth CSRF states, and per-session osu! OAuth tokens. */
@Repository
public class SessionTokenRepository {
    public static final Duration STATE_EXPIRATION = Duration.ofMinutes(10);
    public static final Duration SESSION_EXPIRATION = Duration.ofDays(30);
    private static final int SESSION_TOKEN_BYTES = 32;

    private final SqliteStore store;

    public SessionTokenRepository(SqliteStore store) {
        this.store = store;
    }

    public record Session(String sessionId, long playerId, Instant createdAt, Instant expiresAt) {}

    public record OAuthTokens(
            String sessionId,
            long playerId,
            String accessToken,
            String refreshToken,
            Instant expiresAt
    ) {}

    public void storeState(String state) {
        Instant now = Instant.now();
        store.inTransaction(conn -> {
            SqliteStore.execute(conn, "DELETE FROM oauth_states WHERE created_at < ?",
                    SqliteStore.toEpochSeconds(now.minus(STATE_EXPIRATION)));
            SqliteStore.execute(conn, "INSERT INTO oauth_states (state, created_at) VALUES (?, ?)",
                    state, SqliteStore.toEpochSeconds(now));
        });
    }

    public boolean consumeState(String state) {
        return store.execute("DELETE FROM oauth_states WHERE state = ? AND created_at >= ?",
                state, SqliteStore.toEpochSeconds(Instant.now().minus(STATE_EXPIRATION))) == 1;
    }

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

    public void deleteSession(String sessionId) {
        if (sessionId != null && !sessionId.isBlank()) {
            store.execute("DELETE FROM sessions WHERE session_id = ?", sessionId);
        }
    }

    public Optional<Long> getSessionPlayerId(String sessionId) {
        return getSession(sessionId).map(Session::playerId);
    }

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

    public Optional<OAuthTokens> getTokens(String sessionId) {
        return store.queryOne(
                "SELECT session_id, player_id, access_token, refresh_token, expires_at FROM oauth_tokens WHERE session_id = ?",
                rs -> new OAuthTokens(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                        SqliteStore.fromEpochSeconds(rs.getDouble(5))),
                sessionId);
    }

    public void updateTokens(String sessionId, String accessToken, String refreshToken, Duration expiresIn) {
        Instant now = Instant.now();
        store.execute("UPDATE oauth_tokens SET access_token = ?, refresh_token = ?, expires_at = ?, updated_at = ? WHERE session_id = ?",
                accessToken, refreshToken, SqliteStore.toEpochSeconds(now.plus(expiresIn)),
                SqliteStore.toEpochSeconds(now), sessionId);
    }
}
