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
    """Return effective beatmap_variants statistics for one mod combination."""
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
    """Insert the base beatmap (no mods); beatmap_id is PRIMARY KEY so duplicates are ignored."""
    conn.execute(
        f"INSERT OR IGNORE INTO beatmaps ({', '.join(BEATMAP_COLUMNS)}) "
        f"VALUES ({', '.join('?' for _ in BEATMAP_COLUMNS)})",
        tuple(beatmap_data[col] for col in BEATMAP_COLUMNS),
    )


def insert_variant(conn, beatmap_id, mods, base_data, difficulty_result):
    """Insert or update one beatmap + mod variant with its effective stats. Return (variant_id, mods_string)."""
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
    """
    Mark variant_id with the folder's tournament slot (matched case-insensitively
    against TOURNAMENT_MODS) if the slot uses mods_string. Return True if set.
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
