"""
Table creation for the two split recommender databases:

  - Catalog DB (immutable at runtime, opened read-only by the live backend):
    beatmaps, beatmap_variants, variant_predictions, classifier_prediction_status.
  - App DB (mutable runtime state, WAL mode):
    sessions, oauth_tokens, oauth_states, feedback_events, scores (+ indexes),
    played_beatmaps, played_beatmaps_sync, discord_links.
"""

# played_beatmaps uses WITHOUT ROWID to cluster rows directly by (player_id, beatmap_id), saving space and avoiding a secondary index lookup.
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

CREATE INDEX IF NOT EXISTS idx_feedback_checked_created
    ON feedback_events(checked_at, created_at);

CREATE INDEX IF NOT EXISTS idx_feedback_played_created
    ON feedback_events(played_at, created_at);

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


def create_catalog_tables(conn):
    """Create the immutable catalog tables in the catalog SQLite database.

    Creates `beatmaps`, `beatmap_variants`, `variant_predictions`, and
    `classifier_prediction_status` if they do not already exist.

    Args:
        conn (sqlite3.Connection): Open catalog SQLite connection.

    Returns:
        None

    Raises:
        sqlite3.Error: If DDL execution or commit fails.
    """
    cursor = conn.cursor()

    cursor.execute("""
        CREATE TABLE IF NOT EXISTS beatmaps (
            beatmap_id TEXT PRIMARY KEY,
            beatmapset_id TEXT,
            md5 TEXT,

            title TEXT NOT NULL,
            artist TEXT NOT NULL,
            creator TEXT NOT NULL,
            version TEXT NOT NULL,
            preview_time REAL NOT NULL,

            year INTEGER NOT NULL DEFAULT 0,
            status TEXT NOT NULL,

            hp_drain REAL NOT NULL,
            circle_size REAL NOT NULL,
            od REAL NOT NULL,
            ar REAL NOT NULL,

            slider_multiplier REAL,
            slider_tick REAL,

            bpm REAL,
            min_bpm REAL,
            max_bpm REAL,

            length_seconds REAL NOT NULL,
            object_count INTEGER NOT NULL
        )
    """)

    cursor.execute("""
        CREATE TABLE IF NOT EXISTS beatmap_variants (
            variant_id INTEGER PRIMARY KEY AUTOINCREMENT,

            beatmap_id TEXT NOT NULL,
            beatmapset_id TEXT,
            mods TEXT NOT NULL,

            year INTEGER NOT NULL DEFAULT 0,
            status TEXT NOT NULL,

            hp_drain REAL NOT NULL,
            circle_size REAL NOT NULL,
            od REAL NOT NULL,
            ar REAL NOT NULL,

            star_rating REAL NOT NULL,
            max_combo INTEGER,

            bpm REAL,
            min_bpm REAL,
            max_bpm REAL,

            length_seconds REAL NOT NULL,
            object_count INTEGER NOT NULL,

            pp REAL,
            pp_aim REAL,
            pp_speed REAL,
            pp_acc REAL,
            pp_flashlight REAL,

            FOREIGN KEY (beatmap_id)
                REFERENCES beatmaps(beatmap_id)
                ON DELETE CASCADE,

            UNIQUE (
                beatmap_id,
                mods
            )
        )
    """)

    cursor.execute("""
        CREATE TABLE IF NOT EXISTS variant_predictions (
            variant_id INTEGER PRIMARY KEY,

            nm1 REAL,
            nm2 REAL,
            nm3 REAL,
            nm4 REAL,
            nm5 REAL,

            FOREIGN KEY (variant_id)
                REFERENCES beatmap_variants(variant_id)
                ON DELETE CASCADE
        )
    """)

    cursor.execute("""
        CREATE TABLE IF NOT EXISTS classifier_prediction_status (
            variant_id INTEGER PRIMARY KEY,
            status TEXT NOT NULL,
            error TEXT,
            FOREIGN KEY (variant_id)
                REFERENCES beatmap_variants(variant_id)
                ON DELETE CASCADE
        )
    """)

    conn.commit()


def create_app_tables(conn):
    """Create all mutable application/player tables in `app.db` using module-local `APP_DB_SCHEMA`.

    Args:
        conn (sqlite3.Connection): Open app SQLite connection.

    Returns:
        None

    Raises:
        sqlite3.Error: If schema execution or commit fails.
    """
    conn.executescript(APP_DB_SCHEMA)
    conn.commit()
