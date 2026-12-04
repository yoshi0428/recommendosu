import os
import sqlite3
from contextlib import contextmanager
from pathlib import Path

PROJECT_ROOT = Path(__file__).resolve().parents[1]

# The immutable beatmap catalog database (beatmaps, beatmap_variants,
# variant_predictions). The live backend opens this read-only; scripts that
# target another file (benchmarks, smoke test) set DB_PATH before connecting.
DB_PATH = Path(
    os.getenv(
        "DB_PATH",
        PROJECT_ROOT / "beatmap_recommender/recommender.db",
    )
)

# The mutable runtime database for all user/app state: OAuth sessions, tokens,
# OAuth states, feedback events, player scores, and full played-beatmap lists.
# Keeping this separate from DB_PATH lets the catalog be swapped atomically and
# keeps DB_PATH's mtime/size stable for the startup columnar cache.
APP_DB_PATH = Path(
    os.getenv(
        "APP_DB_PATH",
        PROJECT_ROOT / "beatmap_recommender/app.db",
    )
)

CONNECTION_TIMEOUT = 60

APP_DB_SCHEMA = """
CREATE TABLE IF NOT EXISTS sessions (
    session_id TEXT PRIMARY KEY,
    player_id INTEGER NOT NULL,
    created_at REAL NOT NULL,
    expires_at REAL NOT NULL
);

CREATE TABLE IF NOT EXISTS oauth_tokens (
    session_id TEXT PRIMARY KEY,
    player_id INTEGER NOT NULL,
    access_token TEXT NOT NULL,
    refresh_token TEXT NOT NULL,
    expires_at REAL NOT NULL,
    created_at REAL NOT NULL,
    updated_at REAL NOT NULL,
    FOREIGN KEY (session_id)
        REFERENCES sessions(session_id)
        ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS oauth_states (
    state TEXT PRIMARY KEY,
    created_at REAL NOT NULL
);

CREATE TABLE IF NOT EXISTS feedback_events (
    event_id INTEGER PRIMARY KEY,
    created_at REAL NOT NULL,
    event_type TEXT NOT NULL,
    player_id INTEGER NOT NULL,
    for_player_id INTEGER NOT NULL,
    recommendation_id TEXT NOT NULL,
    position INTEGER NOT NULL,
    beatmap_id TEXT NOT NULL,
    variant_id INTEGER NOT NULL,
    mods TEXT NOT NULL,
    final_score REAL,
    played_at REAL,
    played_mods TEXT,
    played_rank TEXT,
    checked_at REAL
);

CREATE TABLE IF NOT EXISTS scores (
    score_id TEXT PRIMARY KEY,
    player_id INTEGER NOT NULL,
    beatmap_id TEXT NOT NULL,
    status TEXT,
    score INTEGER,
    max_combo INTEGER,
    accuracy REAL,
    pp REAL,
    rank TEXT,
    mods TEXT,
    created_at TEXT,
    source TEXT
);

CREATE INDEX IF NOT EXISTS idx_scores_player
    ON scores(player_id);

CREATE INDEX IF NOT EXISTS idx_scores_beatmap
    ON scores(beatmap_id);

CREATE INDEX IF NOT EXISTS idx_scores_player_beatmap
    ON scores(player_id, beatmap_id);

CREATE INDEX IF NOT EXISTS idx_scores_player_created
    ON scores(player_id, created_at);

CREATE TABLE IF NOT EXISTS played_beatmaps (
    player_id INTEGER NOT NULL,
    beatmap_id TEXT NOT NULL,
    play_count INTEGER NOT NULL,
    PRIMARY KEY (player_id, beatmap_id)
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS played_beatmaps_sync (
    player_id INTEGER PRIMARY KEY,
    synced_at TEXT NOT NULL,
    beatmap_count INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS discord_links (
    discord_user_id INTEGER PRIMARY KEY,
    player_id INTEGER NOT NULL,
    username TEXT NOT NULL,
    linked_at TEXT NOT NULL
);
"""


def connect_db(read_only: bool = False) -> sqlite3.Connection:
    """
    Connect to the catalog database at DB_PATH.

    The live backend opens this read-only and loads beatmap_variants into the
    columnar VariantTable once at startup.
    """
    path = Path(DB_PATH).resolve()

    if read_only:
        conn = sqlite3.connect(f"{path.as_uri()}?mode=ro", uri=True, timeout=CONNECTION_TIMEOUT)
    else:
        conn = sqlite3.connect(path, timeout=CONNECTION_TIMEOUT)
        conn.execute("PRAGMA journal_mode=WAL")

    conn.execute("PRAGMA foreign_keys=ON")
    return conn


def connect_app_db(read_only: bool = False) -> sqlite3.Connection:
    """
    Connect to the mutable application database at APP_DB_PATH.

    Uses WAL mode and foreign keys (required for ON DELETE CASCADE on
    oauth_tokens) and sqlite3.Row for dict-like column access.
    """
    path = Path(APP_DB_PATH).resolve()

    if read_only:
        conn = sqlite3.connect(f"{path.as_uri()}?mode=ro", uri=True, timeout=CONNECTION_TIMEOUT)
    else:
        path.parent.mkdir(parents=True, exist_ok=True)
        conn = sqlite3.connect(path, timeout=CONNECTION_TIMEOUT)
        conn.execute("PRAGMA journal_mode=WAL")

    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA foreign_keys=ON")
    return conn


@contextmanager
def app_db():
    """
    Open a connection to APP_DB_PATH as one transaction.

    Commits on normal exit, rolls back on exception, and always closes.
    """
    conn = connect_app_db()
    try:
        with conn:
            yield conn
    finally:
        conn.close()


def initialize_app_db():
    """Create all runtime application tables if they do not exist."""
    with app_db() as conn:
        conn.executescript(APP_DB_SCHEMA)


def is_db_path(conn: sqlite3.Connection) -> bool:
    """Return True if conn is connected to the file at DB_PATH."""
    for _, name, filename in conn.execute("PRAGMA database_list"):
        if name == "main":
            return bool(filename) and Path(filename).resolve() == Path(DB_PATH).resolve()

    return False
