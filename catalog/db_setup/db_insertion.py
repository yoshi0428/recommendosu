"""SQLite upsert helpers for catalog beatmaps, mod variants, and player scores."""

from catalog.db_setup.beatmap_mods import (
    apply_bpm_mod,
    apply_length_mod,
    canonicalize_mods,
    get_modded_stats,
)


def insert_base_beatmap(conn, beatmap_data, md5, year, status):
    """Upsert a base (NM) beatmap row into `beatmaps`.

    Preserves `"ranked"` status when a beatmap appears in both ranked and loved
    source folders.

    Args:
        conn (sqlite3.Connection): Open catalog SQLite connection.
        beatmap_data (Mapping[str, object]): Parsed beatmap dict from `parse_osu_file()`
            with resolved `beatmap_id` and `beatmapset_id`.
        md5 (str): 32-character MD5 hex digest of the `.osu` file.
        year (int): Release/ranking year derived from the input folder name.
        status (str): Lowercase map status (e.g. `"ranked"`, `"loved"`).

    Returns:
        None

    Raises:
        KeyError: If any expected beatmap field is missing from `beatmap_data`.
        sqlite3.Error: If the SQLite upsert fails.
    """
    conn.execute(
        """
        INSERT INTO beatmaps (
            beatmap_id,
            beatmapset_id,
            md5,
            title,
            artist,
            creator,
            version,
            preview_time,
            year,
            status,
            hp_drain,
            circle_size,
            od,
            ar,
            slider_multiplier,
            slider_tick,
            bpm,
            min_bpm,
            max_bpm,
            length_seconds,
            object_count
        )
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(beatmap_id) DO UPDATE SET
            beatmapset_id = excluded.beatmapset_id,
            md5 = excluded.md5,
            title = excluded.title,
            artist = excluded.artist,
            creator = excluded.creator,
            version = excluded.version,
            preview_time = excluded.preview_time,
            year = excluded.year,
            status = CASE
                WHEN beatmaps.status = 'ranked' AND excluded.status = 'loved'
                    THEN beatmaps.status
                ELSE excluded.status
            END,
            hp_drain = excluded.hp_drain,
            circle_size = excluded.circle_size,
            od = excluded.od,
            ar = excluded.ar,
            slider_multiplier = excluded.slider_multiplier,
            slider_tick = excluded.slider_tick,
            bpm = excluded.bpm,
            min_bpm = excluded.min_bpm,
            max_bpm = excluded.max_bpm,
            length_seconds = excluded.length_seconds,
            object_count = excluded.object_count
    """,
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
        ),
    )


def insert_variant(
    conn,
    beatmap_id,
    beatmapset_id,
    year,
    status,
    mods,
    base_data,
    difficulty_result,
):
    """Upsert one `(beatmap_id, mods)` variant with its effective modded statistics.

    Args:
        conn (sqlite3.Connection): Open catalog SQLite connection.
        beatmap_id (str): Beatmap primary key stored in `beatmaps`.
        beatmapset_id (str | None): Parent beatmapset ID.
        year (int): Release/ranking year.
        status (str): Lowercase map status (`"ranked"` takes precedence over `"loved"`).
        mods (Sequence[str] | str | None): Mod list or string canonicalized via
            `canonicalize_mods()`.
        base_data (Mapping[str, object]): Parsed base beatmap stats.
        difficulty_result (CalculationResult): Difficulty calculator output.

    Returns:
        tuple[int, str]: `(variant_id, canonical_mods_string)`.

    Raises:
        ValueError: If `mods` contains an unknown mod code.
        RuntimeError: If SQLite does not return `variant_id`.
        sqlite3.Error: If the SQLite upsert fails.
    """
    cursor = conn.cursor()
    mods_string = canonicalize_mods(mods)

    stats = get_modded_stats(base_data, difficulty_result, mods)
    effective_bpm, effective_min_bpm, effective_max_bpm = apply_bpm_mod(
        base_data["bpm"], base_data["min_bpm"], base_data["max_bpm"], mods
    )
    effective_length = apply_length_mod(base_data["length_seconds"], mods)

    cursor.execute(
        """
        INSERT INTO beatmap_variants (
            beatmap_id,
            beatmapset_id,
            mods,
            year,
            status,
            hp_drain,
            circle_size,
            od,
            ar,
            star_rating,
            max_combo,
            bpm,
            min_bpm,
            max_bpm,
            length_seconds,
            object_count,
            pp,
            pp_aim,
            pp_speed,
            pp_acc,
            pp_flashlight
        )
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)

        ON CONFLICT(beatmap_id, mods)
        DO UPDATE SET
            beatmapset_id = excluded.beatmapset_id,
            year = excluded.year,
            status = CASE
                WHEN beatmap_variants.status = 'ranked' AND excluded.status = 'loved'
                    THEN beatmap_variants.status
                ELSE excluded.status
            END,
            hp_drain = excluded.hp_drain,
            circle_size = excluded.circle_size,
            od = excluded.od,
            ar = excluded.ar,
            star_rating = excluded.star_rating,
            max_combo = excluded.max_combo,
            bpm = excluded.bpm,
            min_bpm = excluded.min_bpm,
            max_bpm = excluded.max_bpm,
            length_seconds = excluded.length_seconds,
            object_count = excluded.object_count,
            pp = excluded.pp,
            pp_aim = excluded.pp_aim,
            pp_speed = excluded.pp_speed,
            pp_acc = excluded.pp_acc,
            pp_flashlight = excluded.pp_flashlight

        RETURNING variant_id
        """,
        (
            beatmap_id,
            beatmapset_id,
            mods_string,
            year,
            status,
            stats["hp_drain"],
            stats["circle_size"],
            stats["od"],
            stats["ar"],
            stats["star_rating"],
            stats["max_combo"],
            effective_bpm,
            effective_min_bpm,
            effective_max_bpm,
            effective_length,
            base_data["object_count"],
            stats["pp"],
            stats["pp_aim"],
            stats["pp_speed"],
            stats["pp_acc"],
            stats["pp_flashlight"],
        ),
    )

    row = cursor.fetchone()
    if row is None:
        raise RuntimeError(f"Failed to retrieve variant ID for {beatmap_id} + {mods_string}")

    return row[0], mods_string


def insert_score(conn, score):
    """Upsert one normalized player score into `scores`.

    If the same `score_id` is ingested from both `"top"` and `"recent"` feeds,
    its `source` column merges to `"top,recent"`.

    Args:
        conn (sqlite3.Connection): Open app SQLite connection.
        score (Mapping[str, object]): Score mapping with named bind keys
            (`score_id`, `player_id`, `beatmap_id`, `status`, `score`,
            `max_combo`, `accuracy`, `pp`, `rank`, `mods`, `created_at`, `source`).

    Returns:
        None

    Raises:
        sqlite3.Error: If required bind keys are missing or the upsert fails.
    """
    conn.execute(
        """
        INSERT INTO scores (
            score_id,
            player_id,
            beatmap_id,
            status,
            score,
            max_combo,
            accuracy,
            pp,
            rank,
            mods,
            created_at,
            source
        )
        VALUES (
            :score_id,
            :player_id,
            :beatmap_id,
            :status,
            :score,
            :max_combo,
            :accuracy,
            :pp,
            :rank,
            :mods,
            :created_at,
            :source
        )
        ON CONFLICT(score_id) DO UPDATE SET
            player_id = excluded.player_id,
            beatmap_id = excluded.beatmap_id,
            status = excluded.status,
            score = excluded.score,
            max_combo = excluded.max_combo,
            accuracy = excluded.accuracy,
            pp = excluded.pp,
            rank = excluded.rank,
            mods = excluded.mods,
            created_at = excluded.created_at,
            source = CASE
                WHEN scores.source = excluded.source
                    THEN scores.source
                ELSE 'top,recent'
            END
    """,
        score,
    )
