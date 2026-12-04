"""
SQLite-backed storage for OAuth login state, sessions, and OAuth tokens.
All tables live in the unified runtime database (database.APP_DB_PATH).
"""

import secrets
import time

from beatmap_recommender.database import app_db

_STATE_EXPIRATION_SECONDS = 600

# A session lasts 30 days so that users stay logged in. The osu! access token
# of the session refreshes itself (osu_oauth.get_access_token). A login ends
# when this time runs out or when the user revokes the app on osu!.
SESSION_EXPIRATION_SECONDS = 30 * 86400


# ── OAuth state (CSRF protection) ────────────────────────────────────────────


def store_state(state: str) -> None:
    created_at = time.time()
    expiration_time = created_at - _STATE_EXPIRATION_SECONDS

    with app_db() as conn:
        conn.execute("DELETE FROM oauth_states WHERE created_at < ?", (expiration_time,))
        conn.execute("INSERT INTO oauth_states (state, created_at) VALUES (?, ?)", (state, created_at))


def consume_state(state: str) -> bool:
    """
    Use up an OAuth state if it exists and has not expired.
    A single DELETE makes consumption atomic so a state can never be reused.
    """
    expiration_time = time.time() - _STATE_EXPIRATION_SECONDS

    with app_db() as conn:
        cursor = conn.execute(
            "DELETE FROM oauth_states WHERE state = ? AND created_at >= ?",
            (state, expiration_time),
        )
        return cursor.rowcount == 1


# ── Sessions ─────────────────────────────────────────────────────────────────


def create_session(player_id: int) -> str:
    session_id = secrets.token_urlsafe(32)
    now = time.time()
    expires_at = now + SESSION_EXPIRATION_SECONDS

    with app_db() as conn:
        conn.execute(
            "INSERT INTO sessions (session_id, player_id, created_at, expires_at) VALUES (?, ?, ?, ?)",
            (session_id, player_id, now, expires_at),
        )

    return session_id


def get_session(session_id: str) -> dict | None:
    with app_db() as conn:
        row = conn.execute(
            "SELECT session_id, player_id, created_at, expires_at FROM sessions WHERE session_id = ?",
            (session_id,),
        ).fetchone()

    if row is None:
        return None

    session = dict(row)
    if session["expires_at"] <= time.time():
        delete_session(session_id)
        return None

    return session


def delete_session(session_id: str) -> None:
    with app_db() as conn:
        conn.execute("DELETE FROM sessions WHERE session_id = ?", (session_id,))


def get_current_player(session_id: str | None) -> int:
    if not session_id:
        raise ValueError("Not authenticated.")

    session = get_session(session_id)
    if session is None:
        raise ValueError("Session expired or invalid.")

    return session["player_id"]


# ── OAuth tokens ─────────────────────────────────────────────────────────────


def store_tokens(
    session_id: str,
    player_id: int,
    access_token: str,
    refresh_token: str,
    expires_in: int,
) -> None:
    now = time.time()
    expires_at = now + expires_in

    with app_db() as conn:
        conn.execute(
            """
            INSERT INTO oauth_tokens (
                session_id, player_id, access_token, refresh_token,
                expires_at, created_at, updated_at
            )
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(session_id) DO UPDATE SET
                access_token = excluded.access_token,
                refresh_token = excluded.refresh_token,
                expires_at = excluded.expires_at,
                updated_at = excluded.updated_at
            """,
            (session_id, player_id, access_token, refresh_token, expires_at, now, now),
        )


def get_tokens(session_id: str) -> dict | None:
    with app_db() as conn:
        row = conn.execute(
            "SELECT session_id, player_id, access_token, refresh_token, expires_at FROM oauth_tokens WHERE session_id = ?",
            (session_id,),
        ).fetchone()

    return None if row is None else dict(row)


def update_tokens(
    session_id: str,
    access_token: str,
    refresh_token: str,
    expires_in: int,
) -> None:
    now = time.time()
    expires_at = now + expires_in

    with app_db() as conn:
        conn.execute(
            """
            UPDATE oauth_tokens
            SET access_token = ?, refresh_token = ?, expires_at = ?, updated_at = ?
            WHERE session_id = ?
            """,
            (access_token, refresh_token, expires_at, now, session_id),
        )
