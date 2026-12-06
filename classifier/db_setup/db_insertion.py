"""SQLite insertion helpers for classifier training databases (`beatmaps`, `beatmap_variants`, `tournament_predictions`)."""

from classifier.core.training_data import TOURNAMENT_MODS
from catalog.db_setup.beatmap_mods import (
    apply_bpm_mod,
    apply_length_mod,
    canonicalize_mods,
    get_modded_stats,
)

# The beatmaps columns. parse_osu_file() returns a value with the same key for each.
BEATMAP_COLUMNS = (
    "beatmap_id", "hp_drain", "circle_size", "od", "ar", "slider_multiplier",
    "slider_tick", "bpm", "min_bpm", "max_bpm", "length_seconds", "object_count",
)

# Effective stat columns stored on each beatmap_variants row.
VARIANT_STAT_COLUMNS = (
    "hp_drain", "circle_size", "od", "ar", "star_rating", "max_combo",
    "bpm", "min_bpm", "max_bpm", "length_seconds", "object_count",
    "pp", "pp_aim", "pp_speed", "pp_acc", "pp_flashlight",
)


def build_variant_stats(base_data, difficulty_result, mods):
    """Compute effective `beatmap_variants` statistics for one mod combination.

    Args:
        base_data (Mapping[str, float | int | None]): Parsed base beatmap fields
            from `parse_osu_file()`.
        difficulty_result (CalculationResult): Result object returned by
            `calculate_difficulty()`.
        mods (Sequence[str]): Mod abbreviations applied (e.g. `[]`, `["DT"]`).

    Returns:
        dict[str, float | int | None]: Mapping containing every column in
            `VARIANT_STAT_COLUMNS`.
    """
    stats = get_modded_stats(base_data, difficulty_result, mods)
    bpm, min_bpm, max_bpm = apply_bpm_mod(
        base_data["bpm"], base_data["min_bpm"], base_data["max_bpm"], mods
    )
    return {
        **stats,
        "bpm": bpm,
        "min_bpm": min_bpm,
        "max_bpm": max_bpm,
        "length_seconds": apply_length_mod(base_data["length_seconds"], mods),
        "object_count": base_data["object_count"],
    }


def insert_base_beatmap(conn, beatmap_data):
    """Insert a base (NM) beatmap row if its `beatmap_id` is not yet stored.

    Args:
        conn (sqlite3.Connection): Open classifier database connection.
        beatmap_data (Mapping[str, object]): Dict providing all `BEATMAP_COLUMNS`.

    Returns:
        None

    Raises:
        KeyError: If any key in `BEATMAP_COLUMNS` is missing from `beatmap_data`.
        sqlite3.Error: If the insert fails.
    """
    # INSERT OR IGNORE makes multi-folder / multi-slot re-encountering of the same beatmap idempotent.
    conn.execute(
        f"INSERT OR IGNORE INTO beatmaps ({', '.join(BEATMAP_COLUMNS)}) "
        f"VALUES ({', '.join('?' for _ in BEATMAP_COLUMNS)})",
        tuple(beatmap_data[col] for col in BEATMAP_COLUMNS),
    )


def insert_variant(conn, beatmap_id, mods, base_data, difficulty_result):
    """Upsert one beatmap + mod variant row with its effective statistics.

    Args:
        conn (sqlite3.Connection): Open classifier database connection.
        beatmap_id (str): Beatmap primary key stored in `beatmaps`.
        mods (Sequence[str] | str | None): Mod list or string canonicalized via
            `canonicalize_mods()`.
        base_data (Mapping[str, float | int | None]): Base beatmap stats.
        difficulty_result (CalculationResult): Difficulty calculator output.

    Returns:
        tuple[int, str]: `(variant_id, canonical_mods_string)`.

    Raises:
        ValueError: If `mods` contains an unknown mod abbreviation.
        RuntimeError: If SQLite fails to return `variant_id`.
        sqlite3.Error: If the upsert fails.
    """
    mods_string = canonicalize_mods(mods)
    stats = build_variant_stats(base_data, difficulty_result, mods)
    cols = ("beatmap_id", "mods", *VARIANT_STAT_COLUMNS)
    updates = ", ".join(f"{col} = excluded.{col}" for col in VARIANT_STAT_COLUMNS)
    row = conn.execute(
        f"""
        INSERT INTO beatmap_variants ({", ".join(cols)})
        VALUES ({", ".join("?" for _ in cols)})
        ON CONFLICT(beatmap_id, mods) DO UPDATE SET {updates}
        RETURNING variant_id
        """,
        (beatmap_id, mods_string, *(stats[col] for col in VARIANT_STAT_COLUMNS)),
    ).fetchone()
    if row is None:
        raise RuntimeError(f"Failed to retrieve variant ID for {beatmap_id} + {mods_string}")
    return row[0], mods_string


def insert_tournament_prediction(conn, variant_id, mods_string, folder_name):
    """Record a positive (`1`) tournament slot label for a matching variant.

    Matches `folder_name` case-insensitively against `TOURNAMENT_MODS` and
    writes the label only when the slot's expected mod matches `mods_string`.

    Args:
        conn (sqlite3.Connection): Open classifier database connection.
        variant_id (int): Primary key of the `beatmap_variants` row.
        mods_string (str): Canonical mod string of `variant_id` (e.g. `"NM"`).
        folder_name (str): Slot folder name (e.g. `"NM1"`, `"hd2"`).

    Returns:
        bool: `True` if the slot column matched and was set to `1`, else `False`.

    Raises:
        sqlite3.Error: If the upsert fails.
    """
    col = folder_name.strip().lower()
    if TOURNAMENT_MODS.get(col) != mods_string:
        return False
    # col is a validated TOURNAMENT_MODS key, not untrusted input.
    conn.execute(
        f"INSERT INTO tournament_predictions (variant_id, {col}) VALUES (?, 1) "
        f"ON CONFLICT(variant_id) DO UPDATE SET {col} = 1",
        (variant_id,),
    )
    return True
