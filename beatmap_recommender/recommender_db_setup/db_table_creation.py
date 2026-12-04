"""
Table creation for the two split recommender databases:

  - Catalog DB (immutable at runtime, opened read-only by the live backend):
    beatmaps, beatmap_variants, variant_predictions, classifier_prediction_status.
  - App DB (mutable runtime state, WAL mode):
    sessions, oauth_tokens, oauth_states, feedback_events, scores (+ indexes),
    played_beatmaps, played_beatmaps_sync, discord_links.
"""

from beatmap_recommender.database import APP_DB_SCHEMA


def create_catalog_tables(conn):
    """Create the immutable catalog tables: beatmaps, beatmap_variants, variant_predictions, and classifier_prediction_status."""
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


# Backwards-compatible alias for catalog table creation.
create_tables = create_catalog_tables


def create_app_tables(conn):
    """Create all mutable application/player tables in app.db using database.APP_DB_SCHEMA."""
    conn.executescript(APP_DB_SCHEMA)
    conn.commit()
