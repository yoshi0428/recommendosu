"""SQLite upsert helpers for catalog beatmaps and normalized mod variants."""

from catalog.db_setup.beatmap_mods import canonicalize_mods

_BEATMAP_COLS = (
    "beatmap_id",
    "beatmapset_id",
    "md5",
    "title",
    "artist",
    "creator",
    "version",
    "preview_time",
    "year",
    "last_updated_date",
    "status",
    "hp_drain",
    "circle_size",
    "od",
    "ar",
    "slider_multiplier",
    "slider_tick",
    "bpm",
    "min_bpm",
    "max_bpm",
    "length_seconds",
    "object_count",
    "max_combo",
)

_BEATMAP_CUSTOM_UPDATES = {
    "last_updated_date": (
        "CASE WHEN excluded.last_updated_date > 0 THEN excluded.last_updated_date "
        "ELSE beatmaps.last_updated_date END"
    ),
    "status": (
        "CASE WHEN beatmaps.status = 'ranked' AND excluded.status = 'loved' "
        "THEN beatmaps.status ELSE excluded.status END"
    ),
    "max_combo": "COALESCE(excluded.max_combo, beatmaps.max_combo)",
}

_VARIANT_COLS = (
    "beatmap_id",
    "mods",
    "star_rating",
    "pp",
    "pp_aim",
    "pp_speed",
    "pp_acc",
    "pp_flashlight",
)


def _build_upsert_sql(table, cols, conflict_cols, custom_updates=None, returning=None):
    """Build an `INSERT ... ON CONFLICT DO UPDATE` statement from column tuples."""
    custom = custom_updates or {}
    conflict_set = set(conflict_cols)
    placeholders = ", ".join("?" for _ in cols)
    assignments = ", ".join(
        f"{c} = {custom.get(c, f'excluded.{c}')}"
        for c in cols
        if c not in conflict_set
    )
    sql = (
        f"INSERT INTO {table} ({', '.join(cols)}) VALUES ({placeholders}) "
        f"ON CONFLICT({', '.join(conflict_cols)}) DO UPDATE SET {assignments}"
    )
    return f"{sql} RETURNING {returning}" if returning else sql


_UPSERT_BEATMAP_SQL = _build_upsert_sql(
    "beatmaps", _BEATMAP_COLS, ("beatmap_id",), custom_updates=_BEATMAP_CUSTOM_UPDATES
)
_UPSERT_VARIANT_SQL = _build_upsert_sql(
    "beatmap_variants", _VARIANT_COLS, ("beatmap_id", "mods"), returning="variant_id"
)


def insert_base_beatmap(
    conn,
    beatmap_data,
    md5,
    year,
    status,
    last_updated_date=0,
    max_combo=None,
):
    """Upsert a base (NM) beatmap row into `beatmaps`, preserving `ranked` over `loved`."""
    resolved_max_combo = beatmap_data.get("max_combo") if max_combo is None else max_combo
    conn.execute(
        _UPSERT_BEATMAP_SQL,
        (
            str(beatmap_data["beatmap_id"]),
            beatmap_data["beatmapset_id"],
            md5,
            beatmap_data["title"],
            beatmap_data["artist"],
            beatmap_data["creator"],
            beatmap_data["version"],
            beatmap_data["preview_time"],
            year,
            int(last_updated_date or 0),
            status,
            beatmap_data["hp_drain"],
            beatmap_data["circle_size"],
            beatmap_data["od"],
            beatmap_data["ar"],
            beatmap_data["slider_multiplier"],
            beatmap_data["slider_tick"],
            beatmap_data["bpm"],
            beatmap_data["min_bpm"],
            beatmap_data["max_bpm"],
            beatmap_data["length_seconds"],
            beatmap_data["object_count"],
            resolved_max_combo,
        ),
    )


def insert_variant(conn, beatmap_id, mods, difficulty_result):
    """Upsert one normalized `(beatmap_id, mods)` variant row and return `(variant_id, mods)`."""
    mods_string = canonicalize_mods(mods)
    row = conn.execute(
        _UPSERT_VARIANT_SQL,
        (
            beatmap_id,
            mods_string,
            difficulty_result.stars,
            difficulty_result.pp,
            difficulty_result.pp_aim,
            difficulty_result.pp_speed,
            difficulty_result.pp_acc,
            difficulty_result.pp_flashlight,
        ),
    ).fetchone()
    if row is None:
        raise RuntimeError(f"Failed to retrieve variant ID for {beatmap_id} + {mods_string}")
    return row[0], mods_string
