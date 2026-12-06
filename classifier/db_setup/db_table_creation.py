"""Schema creation for classifier SQLite databases (`beatmaps`, `beatmap_variants`, `tournament_predictions`)."""

from classifier.core.training_data import TOURNAMENT_MODS


def create_tables(conn):
    """Create the classifier database schema if tables do not already exist.

    Tables created:
      - `beatmaps`: one row per osu! difficulty (base NM stats).
      - `beatmap_variants`: effective stats per `(beatmap_id, mods)`.
      - `tournament_predictions`: indicator (`1`) for each tournament slot column
        defined in `TOURNAMENT_MODS`.

    Args:
        conn (sqlite3.Connection): Open SQLite connection to initialize.

    Returns:
        None

    Raises:
        sqlite3.Error: If DDL execution or commit fails.
    """
    conn.execute("""
        CREATE TABLE IF NOT EXISTS beatmaps (
            beatmap_id TEXT PRIMARY KEY,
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

    # Each variant row holds the EFFECTIVE statistics of the variant (e.g. NM, DT, HR).
    conn.execute("""
        CREATE TABLE IF NOT EXISTS beatmap_variants (
            variant_id INTEGER PRIMARY KEY AUTOINCREMENT,
            beatmap_id TEXT NOT NULL,
            mods TEXT NOT NULL,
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
            FOREIGN KEY (beatmap_id) REFERENCES beatmaps(beatmap_id) ON DELETE CASCADE,
            UNIQUE (beatmap_id, mods)
        )
    """)

    slot_cols = ",\n            ".join(f"{col} REAL" for col in TOURNAMENT_MODS)
    conn.execute(f"""
        CREATE TABLE IF NOT EXISTS tournament_predictions (
            variant_id INTEGER PRIMARY KEY,
            {slot_cols},
            FOREIGN KEY (variant_id) REFERENCES beatmap_variants(variant_id) ON DELETE CASCADE
        )
    """)

    conn.commit()
