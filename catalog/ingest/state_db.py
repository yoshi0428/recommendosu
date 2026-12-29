"""SQLite WAL control plane (`ingest_state.db`) tracking every beatmapset and beatmap's sync, fetch, compute, and quarantine state."""

from __future__ import annotations

import sqlite3
import time
from collections.abc import Mapping
from datetime import date
from pathlib import Path
from typing import Any

# Canonical catalog statuses (`approved` normalizes to `ranked`).
VALID_STATUSES = ("ranked", "loved", "qualified", "pending", "wip", "graveyard")
VOLATILE_STATUSES = ("qualified", "pending", "wip")

# Structured quarantine causes for inspecting rejected unranked/broken beatmaps later.
QUARANTINE_REASONS = (
    "non_standard_mode",
    "empty_or_zero_objects",
    "suspicious_beatmap",
    "parse_error",
    "calc_failed",
    "calc_timeout",
    "invalid_stats",
    "classifier_failed",
    "db_insert_error",
)

STATE_SCHEMA = """
CREATE TABLE IF NOT EXISTS crawl_checkpoints (
    name            TEXT PRIMARY KEY,
    cursor_string   TEXT,
    watermark_ts    TEXT,
    last_beatmap_id INTEGER,
    completed_at    REAL,
    updated_at      REAL NOT NULL
);

CREATE TABLE IF NOT EXISTS beatmapsets (
    beatmapset_id  INTEGER PRIMARY KEY,
    status         TEXT NOT NULL,
    artist         TEXT,
    title          TEXT,
    creator        TEXT,
    submitted_date TEXT,
    last_updated   TEXT,
    ranked_date    TEXT,
    has_video      INTEGER NOT NULL DEFAULT 0,
    last_seen_at   REAL NOT NULL,
    deleted_at     REAL
);

CREATE TABLE IF NOT EXISTS beatmaps (
    beatmap_id        INTEGER PRIMARY KEY,
    beatmapset_id     INTEGER NOT NULL,
    status            TEXT NOT NULL,
    year              INTEGER NOT NULL,
    api_md5           TEXT,
    stored_md5        TEXT,
    computed_md5      TEXT,
    api_ar            REAL,

    fetch_state       TEXT NOT NULL,
    compute_state     TEXT NOT NULL,

    quarantine_reason TEXT,
    quarantine_detail TEXT,
    quarantined_at    REAL,

    retry_count       INTEGER NOT NULL DEFAULT 0,
    next_retry_at     REAL NOT NULL DEFAULT 0,
    last_error        TEXT,
    last_checked_at   REAL NOT NULL DEFAULT 0,
    deleted_at        REAL,

    FOREIGN KEY (beatmapset_id) REFERENCES beatmapsets(beatmapset_id)
);

CREATE INDEX IF NOT EXISTS idx_beatmaps_fetch
    ON beatmaps(fetch_state, next_retry_at, beatmapset_id)
    WHERE deleted_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_beatmaps_compute
    ON beatmaps(compute_state)
    WHERE deleted_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_beatmaps_status_checked
    ON beatmaps(status, last_checked_at)
    WHERE deleted_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_beatmaps_set
    ON beatmaps(beatmapset_id);
"""


_FETCH_READY_WHERE = (
    "deleted_at IS NULL AND fetch_state IN ('pending', 'stale', 'failed') AND next_retry_at <= ?"
)

_STATUS_CODE_MAP = {
    -2: "graveyard",
    -1: "wip",
    0: "pending",
    1: "ranked",
    2: "ranked",  # approved -> ranked
    3: "qualified",
    4: "loved",
}


def normalize_status(raw_status: str | int | None) -> str:
    """Normalize osu! API v2 status strings or numeric codes into canonical lowercase names."""
    if isinstance(raw_status, int):
        return _STATUS_CODE_MAP.get(raw_status, "graveyard")
    s = str(raw_status or "").strip().lower()
    if s == "approved":
        return "ranked"
    return s if s in VALID_STATUSES else "graveyard"


def derive_date_ymd(beatmapset_last_updated: str | None, submitted_date: str | None = None) -> int:
    """Derive packed `YYYYMMDD` UTC integer date from `beatmapset.last_updated` (falling back to `submitted_date`)."""
    for raw in (beatmapset_last_updated, submitted_date):
        if raw and len(raw) >= 10:
            try:
                parsed = date.fromisoformat(raw[:10])
                if 2007 <= parsed.year <= 2100:
                    return parsed.year * 10000 + parsed.month * 100 + parsed.day
            except ValueError:
                pass
    return 0


def derive_year(beatmapset_last_updated: str | None, submitted_date: str | None = None) -> int:
    """Derive catalog `year` from `beatmapset.last_updated` (falling back to `submitted_date`)."""
    for raw in (beatmapset_last_updated, submitted_date):
        if raw and len(raw) >= 4:
            try:
                yr = int(raw[:4])
                if 2007 <= yr <= 2100:
                    return yr
            except ValueError:
                pass
    return 0


def _transition_needs_fetch(prev_fetch: str, md5_changed: bool, was_deleted: bool) -> tuple[str, str, str]:
    if md5_changed:
        return "stale", "pending", "stale"
    new_fetch = "pending" if prev_fetch in ("stored", "missing_404") else prev_fetch
    outcome = "revived" if was_deleted else "unchanged"
    return new_fetch, "pending", outcome


def _transition_already_stored(
    existing: Mapping[str, Any],
    status: str,
    year: int,
    was_deleted: bool,
) -> tuple[str, str, str]:
    prev_compute = existing["compute_state"]
    if prev_compute == "quarantined":
        return "stored", "quarantined", "unchanged"

    stored_md5 = existing["stored_md5"]
    computed_md5 = existing["computed_md5"]
    if computed_md5 != stored_md5:
        return "stored", "pending", "revived" if was_deleted else "unchanged"

    status_or_year_changed = (existing["status"] != status) or (year > 0 and existing["year"] != year)
    if status_or_year_changed:
        return "stored", "status_dirty", "status_dirty"
    if prev_compute == "status_dirty":
        return "stored", "status_dirty", "unchanged"
    return "stored", "computed", "revived" if was_deleted else "unchanged"


def _resolve_beatmap_transition(
    existing: Mapping[str, Any],
    status: str,
    year: int,
    api_md5: str | None,
) -> tuple[str, str, str, bool]:
    stored_md5 = existing["stored_md5"]
    was_deleted = existing["deleted_at"] is not None
    md5_changed = api_md5 is not None and stored_md5 is not None and api_md5 != stored_md5
    if stored_md5 is None or md5_changed:
        new_fetch, new_compute, outcome = _transition_needs_fetch(existing["fetch_state"], md5_changed, was_deleted)
        return new_fetch, new_compute, outcome, md5_changed
    new_fetch, new_compute, outcome = _transition_already_stored(existing, status, year, was_deleted)
    return new_fetch, new_compute, outcome, False


class IngestStateDB:
    """Persistent resumable state database for unified beatmap ingestion and monthly sync."""

    def __init__(self, db_path: str | Path):
        self.db_path = Path(db_path)
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self.conn = sqlite3.connect(self.db_path)
        self.conn.row_factory = sqlite3.Row
        self.conn.execute("PRAGMA journal_mode = WAL")
        self.conn.execute("PRAGMA synchronous = NORMAL")
        self.conn.execute("PRAGMA foreign_keys = ON")
        self.conn.execute("PRAGMA temp_store = MEMORY")
        self.conn.executescript(STATE_SCHEMA)
        self.conn.commit()

    def close(self) -> None:
        try:
            if self.conn.in_transaction:
                self.conn.commit()
        finally:
            self.conn.close()

    def __enter__(self) -> "IngestStateDB":
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self.close()

    # ------------------------------------------------------------------
    # Checkpoints
    # ------------------------------------------------------------------
    def get_checkpoint(self, name: str) -> Mapping[str, Any] | None:
        return self.conn.execute("SELECT * FROM crawl_checkpoints WHERE name = ?", (name,)).fetchone()

    def save_checkpoint(
        self,
        name: str,
        *,
        cursor_string: str | None = None,
        watermark_ts: str | None = None,
        last_beatmap_id: int | None = None,
        completed_at: float | None = None,
    ) -> None:
        now = time.time()
        self.conn.execute(
            """
            INSERT INTO crawl_checkpoints (name, cursor_string, watermark_ts, last_beatmap_id, completed_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(name) DO UPDATE SET
                cursor_string = excluded.cursor_string,
                watermark_ts = COALESCE(excluded.watermark_ts, crawl_checkpoints.watermark_ts),
                last_beatmap_id = COALESCE(excluded.last_beatmap_id, crawl_checkpoints.last_beatmap_id),
                completed_at = COALESCE(excluded.completed_at, crawl_checkpoints.completed_at),
                updated_at = excluded.updated_at
            """,
            (name, cursor_string, watermark_ts, last_beatmap_id, completed_at, now),
        )
        self.conn.commit()

    # ------------------------------------------------------------------
    # API ingestion & status transitions
    # ------------------------------------------------------------------
    def _upsert_beatmapset_row(
        self,
        bset: dict[str, Any],
        *,
        sid: int,
        set_status: str,
        last_updated: str | None,
        ts: float,
        preserve_nulls: bool = False,
    ) -> None:
        update_cols = (
            "artist = COALESCE(excluded.artist, beatmapsets.artist), "
            "title = COALESCE(excluded.title, beatmapsets.title), "
            "creator = COALESCE(excluded.creator, beatmapsets.creator), "
            "submitted_date = COALESCE(excluded.submitted_date, beatmapsets.submitted_date), "
            "last_updated = COALESCE(excluded.last_updated, beatmapsets.last_updated), "
            "ranked_date = COALESCE(excluded.ranked_date, beatmapsets.ranked_date)"
            if preserve_nulls
            else "artist = excluded.artist, title = excluded.title, creator = excluded.creator, "
            "submitted_date = excluded.submitted_date, last_updated = excluded.last_updated, "
            "ranked_date = excluded.ranked_date"
        )
        self.conn.execute(
            f"""
            INSERT INTO beatmapsets (
                beatmapset_id, status, artist, title, creator,
                submitted_date, last_updated, ranked_date, has_video, last_seen_at, deleted_at
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL)
            ON CONFLICT(beatmapset_id) DO UPDATE SET
                status = excluded.status,
                {update_cols},
                has_video = excluded.has_video,
                last_seen_at = excluded.last_seen_at,
                deleted_at = NULL
            """,
            (
                sid,
                set_status,
                bset.get("artist"),
                bset.get("title"),
                bset.get("creator"),
                bset.get("submitted_date"),
                last_updated,
                bset.get("ranked_date"),
                1 if bset.get("video") else 0,
                ts,
            ),
        )

    def upsert_api_beatmapset(self, bset: dict[str, Any], *, now: float | None = None, commit: bool = False) -> dict[str, int]:
        """Upsert one osu! API v2 beatmapset and all its osu!standard (`mode_int == 0`) beatmaps.

        Returns transition counts (`new`, `stale`, `status_dirty`, `unchanged`, `revived`).
        """
        ts = time.time() if now is None else now
        sid = int(bset["id"])
        set_status = normalize_status(bset.get("status"))
        last_updated = bset.get("last_updated")
        year = derive_year(last_updated, bset.get("submitted_date"))
        self._upsert_beatmapset_row(bset, sid=sid, set_status=set_status, last_updated=last_updated, ts=ts)

        counts = {"new": 0, "stale": 0, "status_dirty": 0, "unchanged": 0, "revived": 0}
        for bm in bset.get("beatmaps", []):
            if bm.get("mode_int") != 0:
                continue
            outcome = self._upsert_api_beatmap_row(
                beatmap_id=int(bm["id"]),
                beatmapset_id=sid,
                status=normalize_status(bm.get("status") or set_status),
                year=year,
                api_md5=(bm.get("checksum") or "").lower() or None,
                api_ar=bm.get("ar"),
                now=ts,
            )
            counts[outcome] += 1

        if commit:
            self.conn.commit()
        return counts

    def upsert_api_beatmap_standalone(self, bm: dict[str, Any], *, now: float | None = None) -> str | None:
        """Upsert a single beatmap object returned by `GET /api/v2/beatmaps?ids[]=...` (includes nested `beatmapset`)."""
        if bm.get("mode_int") != 0:
            return None
        ts = time.time() if now is None else now
        bset = bm.get("beatmapset") or {}
        sid = int(bm.get("beatmapset_id") or bset["id"])
        set_status = normalize_status(bset.get("status") or bm.get("status"))
        last_updated = bset.get("last_updated") or bm.get("last_updated")
        year = derive_year(last_updated, bset.get("submitted_date"))
        self._upsert_beatmapset_row(
            bset, sid=sid, set_status=set_status, last_updated=last_updated, ts=ts, preserve_nulls=True
        )
        return self._upsert_api_beatmap_row(
            beatmap_id=int(bm["id"]),
            beatmapset_id=sid,
            status=normalize_status(bm.get("status") or set_status),
            year=year,
            api_md5=(bm.get("checksum") or "").lower() or None,
            api_ar=bm.get("ar"),
            now=ts,
        )

    def _upsert_api_beatmap_row(
        self,
        *,
        beatmap_id: int,
        beatmapset_id: int,
        status: str,
        year: int,
        api_md5: str | None,
        api_ar: float | None,
        now: float,
    ) -> str:
        existing = self.conn.execute(
            """
            SELECT status, year, api_md5, stored_md5, computed_md5,
                   fetch_state, compute_state, deleted_at
            FROM beatmaps WHERE beatmap_id = ?
            """,
            (beatmap_id,),
        ).fetchone()

        if existing is None:
            self.conn.execute(
                """
                INSERT INTO beatmaps (
                    beatmap_id, beatmapset_id, status, year, api_md5, api_ar,
                    fetch_state, compute_state, last_checked_at
                )
                VALUES (?, ?, ?, ?, ?, ?, 'pending', 'pending', ?)
                """,
                (beatmap_id, beatmapset_id, status, year, api_md5, api_ar, now),
            )
            return "new"

        new_fetch, new_compute, outcome, md5_changed = _resolve_beatmap_transition(existing, status, year, api_md5)

        # Clear quarantine if file contents changed so the updated map gets a fresh attempt.
        clear_flag = 1 if md5_changed else 0
        self.conn.execute(
            """
            UPDATE beatmaps SET
                beatmapset_id = ?,
                status = ?,
                year = CASE WHEN ? > 0 THEN ? ELSE year END,
                api_md5 = COALESCE(?, api_md5),
                api_ar = COALESCE(?, api_ar),
                fetch_state = ?,
                compute_state = ?,
                quarantine_reason = CASE WHEN ? THEN NULL ELSE quarantine_reason END,
                quarantine_detail = CASE WHEN ? THEN NULL ELSE quarantine_detail END,
                quarantined_at = CASE WHEN ? THEN NULL ELSE quarantined_at END,
                retry_count = CASE WHEN ? THEN 0 ELSE retry_count END,
                next_retry_at = CASE WHEN ? THEN 0 ELSE next_retry_at END,
                last_checked_at = ?,
                deleted_at = NULL
            WHERE beatmap_id = ?
            """,
            (
                beatmapset_id,
                status,
                year,
                year,
                api_md5,
                api_ar,
                new_fetch,
                new_compute,
                clear_flag,
                clear_flag,
                clear_flag,
                clear_flag,
                clear_flag,
                now,
                beatmap_id,
            ),
        )
        return outcome

    # ------------------------------------------------------------------
    # Fetch queue & transitions
    # ------------------------------------------------------------------
    def count_fetch_diffs(self, *, limit_sets: int | None = None, now: float | None = None) -> int:
        """Count beatmap diffs currently ready to fetch (optionally capped to the first `limit_sets` sets)."""
        ts = time.time() if now is None else now
        if limit_sets is None:
            return int(self.conn.execute(f"SELECT COUNT(*) FROM beatmaps WHERE {_FETCH_READY_WHERE}", (ts,)).fetchone()[0])
        return int(
            self.conn.execute(
                f"""
                SELECT COUNT(*) FROM beatmaps
                WHERE {_FETCH_READY_WHERE}
                  AND beatmapset_id IN (
                      SELECT DISTINCT beatmapset_id FROM beatmaps
                      WHERE {_FETCH_READY_WHERE}
                      ORDER BY beatmapset_id
                      LIMIT ?
                  )
                """,
                (ts, ts, limit_sets),
            ).fetchone()[0]
        )

    def get_fetch_batches(
        self,
        limit_sets: int = 200,
        now: float | None = None,
        *,
        after_sid: int = 0,
    ) -> list[tuple[int, list[Mapping[str, Any]]]]:
        """Return up to `limit_sets` beatmapsets (with `beatmapset_id > after_sid`) ready to fetch."""
        ts = time.time() if now is None else now
        set_rows = self.conn.execute(
            f"""
            SELECT DISTINCT beatmapset_id FROM beatmaps
            WHERE {_FETCH_READY_WHERE} AND beatmapset_id > ?
            ORDER BY beatmapset_id
            LIMIT ?
            """,
            (ts, after_sid, limit_sets),
        ).fetchall()
        if not set_rows:
            return []
        sids = [r["beatmapset_id"] for r in set_rows]
        placeholders = ",".join("?" * len(sids))
        bm_rows = self.conn.execute(
            f"""
            SELECT beatmap_id, beatmapset_id, status, api_md5, stored_md5, fetch_state, retry_count
            FROM beatmaps
            WHERE {_FETCH_READY_WHERE} AND beatmapset_id IN ({placeholders})
            ORDER BY beatmapset_id, beatmap_id
            """,
            (ts, *sids),
        ).fetchall()
        grouped: dict[int, list[Mapping[str, Any]]] = {}
        for r in bm_rows:
            grouped.setdefault(r["beatmapset_id"], []).append(r)
        return [(sid, grouped[sid]) for sid in sids if sid in grouped]

    def mark_fetched(self, beatmap_id: int, stored_md5: str, *, commit: bool = False) -> None:
        """Record that verified `.osu` bytes are stored in the shard."""
        self.conn.execute(
            """
            UPDATE beatmaps SET
                stored_md5 = ?,
                fetch_state = 'stored',
                compute_state = CASE
                    WHEN computed_md5 = ? AND compute_state != 'quarantined' THEN 'computed'
                    ELSE 'pending'
                END,
                quarantine_reason = CASE WHEN computed_md5 != ? OR computed_md5 IS NULL THEN NULL ELSE quarantine_reason END,
                quarantine_detail = CASE WHEN computed_md5 != ? OR computed_md5 IS NULL THEN NULL ELSE quarantine_detail END,
                quarantined_at = CASE WHEN computed_md5 != ? OR computed_md5 IS NULL THEN NULL ELSE quarantined_at END,
                retry_count = 0,
                next_retry_at = 0,
                last_error = NULL
            WHERE beatmap_id = ?
            """,
            (stored_md5, stored_md5, stored_md5, stored_md5, stored_md5, beatmap_id),
        )
        if commit:
            self.conn.commit()

    def mark_fetch_failed(
        self,
        beatmap_id: int,
        error: str,
        *,
        permanent_missing: bool = False,
        backoff_seconds: float = 3600.0,
        commit: bool = False,
    ) -> None:
        """Record a transient or permanent fetch failure with backoff scheduling."""
        now = time.time()
        if permanent_missing:
            self.conn.execute(
                """
                UPDATE beatmaps SET
                    fetch_state = 'missing_404',
                    last_error = ?,
                    last_checked_at = ?
                WHERE beatmap_id = ?
                """,
                (error[:500], now, beatmap_id),
            )
        else:
            self.conn.execute(
                """
                UPDATE beatmaps SET
                    fetch_state = 'failed',
                    retry_count = retry_count + 1,
                    next_retry_at = ? + MIN(? * (1 << MIN(retry_count, 6)), 86400 * 7),
                    last_error = ?
                WHERE beatmap_id = ?
                """,
                (now, backoff_seconds, error[:500], beatmap_id),
            )
        if commit:
            self.conn.commit()

    def mark_deleted(self, beatmap_id: int, *, now: float | None = None, commit: bool = False) -> None:
        ts = time.time() if now is None else now
        self.conn.execute(
            "UPDATE beatmaps SET deleted_at = ?, last_checked_at = ? WHERE beatmap_id = ?",
            (ts, ts, beatmap_id),
        )
        if commit:
            self.conn.commit()

    # ------------------------------------------------------------------
    # Compute & Quarantine transitions
    # ------------------------------------------------------------------
    def mark_computed(self, beatmap_id: int, computed_md5: str, *, commit: bool = False) -> None:
        self.conn.execute(
            """
            UPDATE beatmaps SET
                computed_md5 = ?,
                compute_state = 'computed',
                quarantine_reason = NULL,
                quarantine_detail = NULL,
                quarantined_at = NULL,
                last_error = NULL
            WHERE beatmap_id = ?
            """,
            (computed_md5, beatmap_id),
        )
        if commit:
            self.conn.commit()

    def mark_status_synced(self, beatmap_ids: list[int], *, commit: bool = True) -> None:
        if not beatmap_ids:
            return
        self.conn.executemany(
            "UPDATE beatmaps SET compute_state = 'computed' WHERE beatmap_id = ? AND compute_state = 'status_dirty'",
            [(bid,) for bid in beatmap_ids],
        )
        if commit:
            self.conn.commit()

    def mark_quarantined(
        self,
        beatmap_id: int,
        reason: str,
        detail: str,
        *,
        now: float | None = None,
        commit: bool = False,
    ) -> None:
        """Mark a beatmap as quarantined with an inspectable cause and clear its `computed_md5`."""
        ts = time.time() if now is None else now
        self.conn.execute(
            """
            UPDATE beatmaps SET
                computed_md5 = NULL,
                compute_state = 'quarantined',
                quarantine_reason = ?,
                quarantine_detail = ?,
                quarantined_at = ?
            WHERE beatmap_id = ?
            """,
            (reason, detail[:1000], ts, beatmap_id),
        )
        if commit:
            self.conn.commit()

    # ------------------------------------------------------------------
    # Inspection / Summary queries
    # ------------------------------------------------------------------
    def summary(self) -> dict[str, Any]:
        """Return compact dashboard counters across statuses, fetch states, compute states, and quarantines."""
        def _count_by(col: str) -> dict[str, int]:
            return dict(
                self.conn.execute(f"SELECT {col}, COUNT(*) FROM beatmaps WHERE deleted_at IS NULL GROUP BY {col}").fetchall()
            )

        quarantined = dict(
            self.conn.execute(
                """
                SELECT COALESCE(quarantine_reason, 'unknown'), COUNT(*)
                FROM beatmaps
                WHERE deleted_at IS NULL AND compute_state = 'quarantined'
                GROUP BY quarantine_reason
                """
            ).fetchall()
        )
        deleted = self.conn.execute("SELECT COUNT(*) FROM beatmaps WHERE deleted_at IS NOT NULL").fetchone()[0]
        total_sets = self.conn.execute("SELECT COUNT(*) FROM beatmapsets WHERE deleted_at IS NULL").fetchone()[0]
        return {
            "total_sets": total_sets,
            "by_status": _count_by("status"),
            "by_fetch_state": _count_by("fetch_state"),
            "by_compute_state": _count_by("compute_state"),
            "quarantined_by_reason": quarantined,
            "deleted": deleted,
        }
