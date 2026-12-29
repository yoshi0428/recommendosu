"""Stage 3: Incremental catalog DB + NM1-NM5 builder with per-map worker timeouts and full-beatmap quarantine.

Design invariants:
  - Status/year-only changes (`compute_state = 'status_dirty'`) apply via fast SQL UPDATE with zero recompute.
  - Deleted beatmaps (`deleted_at IS NOT NULL`) are pruned from `recommender.db` (cascading to variants/predictions).
  - Any failure during parsing, 20-mod `rosu-pp-py` calculation, timeout, invalid stats, `is_suspicious()`, or NM1-NM5
    classification quarantines the ENTIRE beatmap out of `recommender.db` with an inspectable `quarantine_reason` and
    `quarantine_detail`, while preserving its exact raw `.osu` bytes in `OsuShardStore`.
"""

from __future__ import annotations

import logging
import math
import multiprocessing
import sqlite3
import time
from collections import Counter
from collections.abc import Mapping
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable

from catalog.db_setup.beatmap_mods import (
    MOD_VARIANTS,
    NM_LABELS,
    SimpleCalcResult,
    build_variant_stats,
    calculate_variants_rosu,
    parse_mod_string,
)
from catalog.db_setup.db_insertion import insert_base_beatmap, insert_variant
from catalog.db_setup.db_table_creation import create_catalog_tables
from catalog.db_setup.parser import parse_osu_bytes
from catalog.ingest.progress import DEFAULT_HEARTBEAT_SECONDS, ProgressTracker
from catalog.ingest.shard_store import OsuShardStore
from catalog.ingest.state_db import IngestStateDB, derive_date_ymd
from classifier.core.features import STAT_MODS

log = logging.getLogger(__name__)

DEFAULT_CALC_TIMEOUT_SEC = 30.0
DEFAULT_BATCH_SIZE = 200


def _timed_worker_loop(conn_child) -> None:
    """Persistent child process running in-memory `rosu-pp-py` calculations with hard-timeout isolation."""
    try:
        import rosu_pp_py as _rosu  # noqa: F401

        conn_child.send({"ready": True})
    except Exception as exc:
        try:
            conn_child.send({"ready": False, "error": f"{type(exc).__name__}: {exc}"})
        except OSError:
            pass
        conn_child.close()
        return

    try:
        while True:
            try:
                msg = conn_child.recv()
            except EOFError:
                break
            if msg is None:
                break
            _beatmap_id, raw_bytes = msg
            try:
                conn_child.send(calculate_variants_rosu(raw_bytes, lazer=True))
            except Exception as exc:
                conn_child.send({"ok": False, "reason": "calc_failed", "detail": f"{type(exc).__name__}: {exc}"})
    finally:
        conn_child.close()


class TimedDifficultyPool:
    """Worker pool that enforces a strict per-beatmap timeout and respawns wedged workers."""

    def __init__(self, workers: int = 4, timeout_sec: float = DEFAULT_CALC_TIMEOUT_SEC):
        self.workers = max(1, workers)
        self.timeout_sec = timeout_sec
        self._ctx = multiprocessing.get_context("spawn")
        self._slots: list[tuple[Any, Any]] = []

    def start(self) -> None:
        self._slots = [self._spawn_slot() for _ in range(self.workers)]

    def _spawn_slot(self):
        parent_conn, child_conn = self._ctx.Pipe()
        proc = self._ctx.Process(target=_timed_worker_loop, args=(child_conn,), daemon=True)
        proc.start()
        child_conn.close()
        if not parent_conn.poll(60.0):
            proc.kill()
            proc.join(timeout=5)
            parent_conn.close()
            raise RuntimeError("Difficulty worker timed out during startup")
        try:
            handshake = parent_conn.recv()
        except EOFError as exc:
            proc.join(timeout=5)
            parent_conn.close()
            raise RuntimeError(f"Difficulty worker exited during startup (code={proc.exitcode})") from exc
        if not handshake.get("ready"):
            proc.join(timeout=5)
            parent_conn.close()
            raise RuntimeError(f"Difficulty worker startup failed: {handshake.get('error', 'unknown error')}")
        return proc, parent_conn

    def _kill_and_respawn(self, slot_idx: int) -> None:
        proc, parent_conn = self._slots[slot_idx]
        try:
            parent_conn.close()
        except OSError:
            pass
        if proc.is_alive():
            proc.kill()
        proc.join(timeout=5)
        self._slots[slot_idx] = self._spawn_slot()

    def _poll_slot(self, slot_idx: int, started: float, now: float) -> tuple[bool, dict[str, Any] | None]:
        """Check one active slot; returns `(finished, payload)` and respawns the slot if crashed or timed out."""
        proc, conn = self._slots[slot_idx]
        if conn.poll(0.01):
            try:
                return True, conn.recv()
            except EOFError:
                self._kill_and_respawn(slot_idx)
                return True, {"ok": False, "reason": "calc_failed", "detail": "worker process crashed unexpectedly"}
        if not proc.is_alive():
            exitcode = proc.exitcode
            self._kill_and_respawn(slot_idx)
            return True, {"ok": False, "reason": "calc_failed", "detail": f"worker exited with code {exitcode}"}
        if (now - started) > self.timeout_sec:
            self._kill_and_respawn(slot_idx)
            return True, {"ok": False, "reason": "calc_timeout", "detail": f"exceeded {self.timeout_sec:.1f}s calculation timeout"}
        return False, None

    def compute_batch(self, items: list[tuple[int, bytes]]) -> dict[int, dict[str, Any]]:
        """Compute 20-mod variants for `(beatmap_id, raw_bytes)` items with per-map timeout."""
        if not items:
            return {}
        if not self._slots:
            self.start()

        results: dict[int, dict[str, Any]] = {}
        in_flight: dict[int, tuple[int, float]] = {}
        queue_idx = 0

        def _dispatch(slot_idx: int) -> None:
            nonlocal queue_idx
            if queue_idx >= len(items):
                return
            bid, raw = items[queue_idx]
            queue_idx += 1
            _, conn = self._slots[slot_idx]
            conn.send((bid, raw))
            in_flight[slot_idx] = (bid, time.monotonic())

        for slot_idx in range(min(self.workers, len(items))):
            _dispatch(slot_idx)

        while in_flight:
            now = time.monotonic()
            progressed = False
            for slot_idx in tuple(in_flight):
                bid, started = in_flight[slot_idx]
                finished, payload = self._poll_slot(slot_idx, started, now)
                if finished and payload is not None:
                    results[bid] = payload
                    del in_flight[slot_idx]
                    _dispatch(slot_idx)
                    progressed = True
            if not progressed:
                time.sleep(0.02)

        return results

    def close(self) -> None:
        for proc, conn in self._slots:
            try:
                conn.send(None)
            except Exception:
                pass
            try:
                conn.close()
            except OSError:
                pass
            proc.join(timeout=3)
            if proc.is_alive():
                proc.kill()
                proc.join(timeout=2)
        self._slots.clear()

    def __enter__(self) -> "TimedDifficultyPool":
        self.start()
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self.close()


def _validate_parsed_beatmap(beatmap_data: dict[str, Any] | None) -> tuple[str, str] | None:
    if beatmap_data is None:
        return "non_standard_mode", "parser rejected file (not osu!standard)"
    if (beatmap_data.get("object_count") or 0) <= 0:
        return "empty_or_zero_objects", "object_count=0"
    for key in ("hp_drain", "circle_size", "od"):
        val = beatmap_data.get(key)
        if val is None or not math.isfinite(float(val)):
            return "parse_error", f"missing or non-finite {key}={val!r}"
    length = beatmap_data.get("length_seconds")
    if length is None or not math.isfinite(float(length)) or float(length) < 0:
        return "invalid_stats", f"invalid length_seconds={length!r}"
    return None


def _validate_single_variant(vname: str, res: Any) -> tuple[str, str] | None:
    sr = getattr(res, "stars", None)
    if sr is None or not math.isfinite(float(sr)) or float(sr) < 0:
        return "invalid_stats", f"variant {vname}: invalid stars={sr!r}"
    for pp_attr in ("pp", "pp_aim", "pp_speed", "pp_acc", "pp_flashlight"):
        pv = getattr(res, pp_attr, None)
        if pv is not None and not math.isfinite(float(pv)):
            return "invalid_stats", f"variant {vname}: non-finite {pp_attr}={pv!r}"
    return None


def _validate_variant_results(
    beatmap_data: dict[str, Any], variant_results: dict[str, tuple[list[str], Any]]
) -> tuple[str, str] | None:
    for vname, (_mods, res) in variant_results.items():
        err = _validate_single_variant(vname, res)
        if err is not None:
            return err
    bpm = beatmap_data.get("bpm")
    if bpm is not None and (not math.isfinite(float(bpm)) or float(bpm) <= 0):
        return "invalid_stats", f"invalid bpm={bpm!r}"
    return None


def _build_classifier_stats_by_mod(
    beatmap_data: dict[str, Any], variant_results: dict[str, tuple[list[str], Any]]
) -> dict[str, dict[str, Any]]:
    """Construct the exact `stats_by_mod` dict (`NM`, `HD`, `HR`, `DT`) expected by `classifier/core/features.py`."""
    return {
        mod_name: build_variant_stats(beatmap_data, variant_results[mod_name][1], variant_results[mod_name][0])
        for mod_name in STAT_MODS
    }


def _delete_beatmap_from_catalog(cat_conn: sqlite3.Connection, beatmap_id: int) -> None:
    cat_conn.execute("DELETE FROM beatmaps WHERE beatmap_id = ?", (str(beatmap_id),))


def _quarantine_beatmap(
    state_db: IngestStateDB,
    cat_conn: sqlite3.Connection,
    bid: int,
    reason: str,
    detail: str,
    counts: Counter[str],
) -> None:
    _delete_beatmap_from_catalog(cat_conn, bid)
    state_db.mark_quarantined(bid, reason, detail)
    counts["quarantined"] += 1
    log.warning("Quarantined beatmap %d (%s): %s", bid, reason, detail)


def _default_classify_batch_items(
    batch_items: list[tuple[int, bytes, dict[str, dict[str, Any]]]],
    classifier: Any,
) -> tuple[dict[int, dict[str, float]], dict[int, str]]:
    """Run NM1-NM5 feature extraction + ensemble inference for a batch directly from raw `.osu` bytes.

    Returns `({bid: {NM1..NM5 probs}}, {bid: error_message})` so any failure quarantines that beatmap.
    """
    from classifier.core.inference import classify_batch, model_inputs_from_bytes

    feature_rows = []
    valid_bids = []
    errors: dict[int, str] = {}
    for bid, raw_bytes, stats_by_mod in batch_items:
        try:
            feature_rows.append(model_inputs_from_bytes(raw_bytes, stats_by_mod))
            valid_bids.append(bid)
        except Exception as exc:
            errors[bid] = f"{type(exc).__name__}: {exc}"

    preds_by_bid: dict[int, dict[str, float]] = {}
    if feature_rows:
        for bid, pred in zip(valid_bids, classify_batch(classifier, feature_rows)):
            probs = pred.get("probabilities", {})
            vals = [probs.get(lbl) for lbl in NM_LABELS]
            if any(v is None or not math.isfinite(float(v)) for v in vals):
                errors[bid] = f"non-finite classifier probabilities: {probs}"
            else:
                preds_by_bid[bid] = {lbl: float(probs[lbl]) for lbl in NM_LABELS}

    return preds_by_bid, errors


def _prune_catalog_rows(state_db: IngestStateDB, cat_conn: sqlite3.Connection, catalog_db_path: Path) -> int:
    prune_rows = state_db.conn.execute(
        "SELECT beatmap_id FROM beatmaps WHERE deleted_at IS NOT NULL OR compute_state = 'quarantined'"
    ).fetchall()
    if not prune_rows:
        return 0
    cat_conn.executemany("DELETE FROM beatmaps WHERE beatmap_id = ?", [(str(r["beatmap_id"]),) for r in prune_rows])
    pruned = cat_conn.total_changes
    cat_conn.commit()
    if pruned:
        log.info("[build] pruned %d deleted/quarantined rows from %s", pruned, catalog_db_path.name)
    return pruned


def _sync_status_dirty_rows(state_db: IngestStateDB, cat_conn: sqlite3.Connection) -> int:
    dirty_rows = state_db.conn.execute(
        """
        SELECT b.beatmap_id, b.status, b.year, bs.last_updated, bs.submitted_date
        FROM beatmaps b
        LEFT JOIN beatmapsets bs ON bs.beatmapset_id = b.beatmapset_id
        WHERE b.deleted_at IS NULL AND b.compute_state = 'status_dirty'
        """
    ).fetchall()
    if not dirty_rows:
        return 0
    bm_updates = [
        (r["status"], r["year"], derive_date_ymd(r["last_updated"], r["submitted_date"]), str(r["beatmap_id"]))
        for r in dirty_rows
    ]
    cat_conn.executemany(
        "UPDATE beatmaps SET status = ?, year = ?, last_updated_date = CASE WHEN ? > 0 THEN ? ELSE last_updated_date END WHERE beatmap_id = ?",
        [(st, yr, dt, dt, bid) for st, yr, dt, bid in bm_updates],
    )
    cat_conn.commit()
    state_db.mark_status_synced([int(r["beatmap_id"]) for r in dirty_rows], commit=True)
    log.info("[build] fast-updated status/year/date for %d beatmaps", len(dirty_rows))
    return len(dirty_rows)


def _load_and_parse_chunk(
    chunk: list[Mapping[str, Any]],
    state_db: IngestStateDB,
    shard_store: OsuShardStore,
    cat_conn: sqlite3.Connection,
    counts: Counter[str],
) -> tuple[dict[int, tuple[Any, bytes, dict[str, Any]]], list[tuple[int, bytes]]]:
    parsed_map: dict[int, tuple[Any, bytes, dict[str, Any]]] = {}
    calc_input: list[tuple[int, bytes]] = []
    for row in chunk:
        bid = int(row["beatmap_id"])
        try:
            rec = shard_store.get(bid, verify_md5=True)
        except Exception as exc:
            _quarantine_beatmap(state_db, cat_conn, bid, "parse_error", f"shard read error: {exc}", counts)
            continue
        if rec is None:
            state_db.conn.execute(
                "UPDATE beatmaps SET fetch_state = 'pending', stored_md5 = NULL WHERE beatmap_id = ?", (bid,)
            )
            counts["missing_from_shard"] += 1
            continue

        try:
            bm_data = parse_osu_bytes(rec.raw_bytes)
        except Exception as exc:
            _quarantine_beatmap(state_db, cat_conn, bid, "parse_error", f"{type(exc).__name__}: {exc}", counts)
            continue

        invalid = _validate_parsed_beatmap(bm_data)
        if invalid is not None:
            _quarantine_beatmap(state_db, cat_conn, bid, invalid[0], invalid[1], counts)
            continue

        assert bm_data is not None
        bm_data["beatmap_id"] = str(bid)
        bm_data["beatmapset_id"] = str(row["beatmapset_id"])
        if bm_data["ar"] is None:
            bm_data["ar"] = row["api_ar"] if row["api_ar"] is not None else bm_data["od"]
        parsed_map[bid] = (row, rec.raw_bytes, bm_data)
        calc_input.append((bid, rec.raw_bytes))
    return parsed_map, calc_input


def _filter_valid_calc_outputs(
    calc_input: list[tuple[int, bytes]],
    calc_outputs: dict[int, dict[str, Any]],
    parsed_map: dict[int, tuple[Any, bytes, dict[str, Any]]],
    state_db: IngestStateDB,
    cat_conn: sqlite3.Connection,
    counts: Counter[str],
) -> tuple[
    list[tuple[int, bytes, dict[str, dict[str, Any]]]],
    dict[int, tuple[Any, dict[str, Any], dict[str, tuple[list[str], Any]]]],
]:
    clf_input: list[tuple[int, bytes, dict[str, dict[str, Any]]]] = []
    ready: dict[int, tuple[Any, dict[str, Any], dict[str, tuple[list[str], Any]]]] = {}
    for bid, raw_bytes in calc_input:
        row, _, bm_data = parsed_map[bid]
        res = calc_outputs.get(bid)
        if not res or not res.get("ok"):
            reason = (res or {}).get("reason", "calc_failed")
            detail = (res or {}).get("detail", "missing calculation output")
            _quarantine_beatmap(state_db, cat_conn, bid, reason, detail, counts)
            continue

        variant_results = res["variant_results"]
        invalid_v = _validate_variant_results(bm_data, variant_results)
        if invalid_v is not None:
            _quarantine_beatmap(state_db, cat_conn, bid, invalid_v[0], invalid_v[1], counts)
            continue

        clf_input.append((bid, raw_bytes, _build_classifier_stats_by_mod(bm_data, variant_results)))
        ready[bid] = (row, bm_data, variant_results)
    return clf_input, ready


def _upsert_prediction_ok(cat_conn: sqlite3.Connection, nm_vid: int, probs: dict[str, float]) -> None:
    cat_conn.execute(
        """
        INSERT INTO variant_predictions (variant_id, nm1, nm2, nm3, nm4, nm5)
        VALUES (?, ?, ?, ?, ?, ?)
        ON CONFLICT(variant_id) DO UPDATE SET
            nm1 = excluded.nm1, nm2 = excluded.nm2, nm3 = excluded.nm3,
            nm4 = excluded.nm4, nm5 = excluded.nm5
        """,
        (nm_vid, probs["NM1"], probs["NM2"], probs["NM3"], probs["NM4"], probs["NM5"]),
    )
    cat_conn.execute(
        """
        INSERT INTO classifier_prediction_status (variant_id, status, error)
        VALUES (?, 'ok', NULL)
        ON CONFLICT(variant_id) DO UPDATE SET status = 'ok', error = NULL
        """,
        (nm_vid,),
    )


def _resolve_classify_fn(
    classify_batch_fn: Callable[
        [list[tuple[int, bytes, dict[str, dict[str, Any]]]]],
        tuple[dict[int, dict[str, float]], dict[int, str]],
    ]
    | None,
) -> Callable[
    [list[tuple[int, bytes, dict[str, dict[str, Any]]]]],
    tuple[dict[int, dict[str, float]], dict[int, str]],
]:
    if classify_batch_fn is not None:
        return classify_batch_fn
    from classifier.core.inference import load_classifier

    loaded_clf = load_classifier()
    return lambda items: _default_classify_batch_items(items, loaded_clf)


def _finalize_catalog_db(cat_conn: sqlite3.Connection, finalize_journal_delete: bool) -> None:
    if finalize_journal_delete:
        cat_conn.execute("PRAGMA wal_checkpoint(TRUNCATE)")
        cat_conn.execute("PRAGMA journal_mode = DELETE")


def _insert_beatmap_atomic(
    cat_conn: sqlite3.Connection,
    state_db: IngestStateDB,
    bid: int,
    row: Mapping[str, Any],
    bm_data: dict[str, Any],
    variant_results: dict[str, tuple[list[str], Any]],
    probs: dict[str, float],
    counts: Counter[str],
) -> None:
    if not cat_conn.in_transaction:
        cat_conn.execute("BEGIN")
    cat_conn.execute("SAVEPOINT bm_upsert")
    try:
        date_ymd = derive_date_ymd(row["last_updated"], row["submitted_date"])
        nm_entry = variant_results.get("NM")
        max_combo = nm_entry[1].max_combo if nm_entry is not None else None
        insert_base_beatmap(
            cat_conn, bm_data, row["stored_md5"], int(row["year"]), row["status"], date_ymd, max_combo=max_combo
        )
        for mods, diff_res in variant_results.values():
            insert_variant(cat_conn, str(bid), mods, diff_res)
        nm_row = cat_conn.execute(
            "SELECT variant_id FROM beatmap_variants WHERE beatmap_id = ? AND mods = 'NM'", (str(bid),)
        ).fetchone()
        if nm_row is None:
            raise RuntimeError("NM variant_id missing after insert")
        _upsert_prediction_ok(cat_conn, int(nm_row[0]), probs)
        cat_conn.execute("RELEASE bm_upsert")
        state_db.mark_computed(bid, row["stored_md5"], commit=False)
        counts["computed"] += 1
    except Exception as exc:
        cat_conn.execute("ROLLBACK TO bm_upsert")
        cat_conn.execute("RELEASE bm_upsert")
        _quarantine_beatmap(state_db, cat_conn, bid, "db_insert_error", f"{type(exc).__name__}: {exc}", counts)


def _process_pending_chunk(
    chunk: list[Mapping[str, Any]],
    state_db: IngestStateDB,
    shard_store: OsuShardStore,
    cat_conn: sqlite3.Connection,
    calc_batch_fn: Callable[[list[tuple[int, bytes]]], dict[int, dict[str, Any]]],
    classify_batch_fn: Callable[
        [list[tuple[int, bytes, dict[str, dict[str, Any]]]]],
        tuple[dict[int, dict[str, float]], dict[int, str]],
    ],
    counts: Counter[str],
) -> None:
    parsed_map, calc_input = _load_and_parse_chunk(chunk, state_db, shard_store, cat_conn, counts)
    calc_outputs = calc_batch_fn(calc_input) if calc_input else {}
    clf_input, ready = _filter_valid_calc_outputs(calc_input, calc_outputs, parsed_map, state_db, cat_conn, counts)

    preds_by_bid, clf_errors = classify_batch_fn(clf_input) if clf_input else ({}, {})
    for bid, err in clf_errors.items():
        _quarantine_beatmap(state_db, cat_conn, bid, "classifier_failed", err, counts)
        ready.pop(bid, None)

    for bid, (row, bm_data, variant_results) in ready.items():
        probs = preds_by_bid.get(bid)
        if probs is None:
            _quarantine_beatmap(state_db, cat_conn, bid, "classifier_failed", "missing prediction output", counts)
            continue
        _insert_beatmap_atomic(cat_conn, state_db, bid, row, bm_data, variant_results, probs, counts)

    cat_conn.commit()
    state_db.conn.commit()


def _migrate_legacy_variants_table(cat_conn: sqlite3.Connection) -> None:
    """Atomically backfill `beatmaps.max_combo` and normalize legacy `beatmap_variants` preserving `variant_id`s."""
    log.info("Migrating legacy beatmap_variants table to normalized schema...")
    cat_conn.commit()
    cat_conn.execute("PRAGMA foreign_keys = OFF")
    try:
        cat_conn.execute("""
            UPDATE beatmaps
            SET max_combo = (
                SELECT MAX(bv.max_combo) FROM beatmap_variants bv WHERE bv.beatmap_id = beatmaps.beatmap_id
            )
            WHERE max_combo IS NULL
        """)
        cat_conn.execute("ALTER TABLE beatmap_variants RENAME TO _beatmap_variants_legacy")
        create_catalog_tables(cat_conn)
        cat_conn.execute("""
            INSERT INTO beatmap_variants (
                variant_id, beatmap_id, mods, star_rating, pp, pp_aim, pp_speed, pp_acc, pp_flashlight
            )
            SELECT variant_id, beatmap_id, mods, star_rating, pp, pp_aim, pp_speed, pp_acc, pp_flashlight
            FROM _beatmap_variants_legacy
            ORDER BY variant_id
        """)
        cat_conn.execute("DROP TABLE _beatmap_variants_legacy")
        cat_conn.commit()
    except Exception:
        cat_conn.rollback()
        raise
    finally:
        cat_conn.execute("PRAGMA foreign_keys = ON")


def _open_catalog_db(catalog_db_path: Path) -> sqlite3.Connection:
    catalog_db_path.parent.mkdir(parents=True, exist_ok=True)
    cat_conn = sqlite3.connect(catalog_db_path)
    cat_conn.execute("PRAGMA foreign_keys = ON")
    cat_conn.execute("PRAGMA journal_mode = WAL")
    cat_conn.execute("PRAGMA synchronous = NORMAL")
    cat_conn.execute("PRAGMA temp_store = MEMORY")
    cat_conn.execute("PRAGMA cache_size = -200000")
    create_catalog_tables(cat_conn)
    bm_cols = {r[1] for r in cat_conn.execute("PRAGMA table_info(beatmaps)").fetchall()}
    migrated = False
    if "last_updated_date" not in bm_cols:
        cat_conn.execute("ALTER TABLE beatmaps ADD COLUMN last_updated_date INTEGER NOT NULL DEFAULT 0")
        migrated = True
    if "max_combo" not in bm_cols:
        cat_conn.execute("ALTER TABLE beatmaps ADD COLUMN max_combo INTEGER")
        migrated = True
    if migrated:
        cat_conn.commit()
    var_cols = {r[1] for r in cat_conn.execute("PRAGMA table_info(beatmap_variants)").fetchall()}
    if "hp_drain" in var_cols:
        _migrate_legacy_variants_table(cat_conn)
    return cat_conn


def _query_pending_rows(state_db: IngestStateDB, limit: int | None) -> list[Mapping[str, Any]]:
    query = """
        SELECT b.beatmap_id, b.beatmapset_id, b.status, b.year, b.stored_md5, b.api_ar,
               bs.last_updated, bs.submitted_date
        FROM beatmaps b
        LEFT JOIN beatmapsets bs ON bs.beatmapset_id = b.beatmapset_id
        WHERE b.deleted_at IS NULL AND b.fetch_state = 'stored' AND b.compute_state = 'pending'
        ORDER BY b.beatmap_id
    """
    if limit is not None:
        return state_db.conn.execute(query + " LIMIT ?", (limit,)).fetchall()
    return state_db.conn.execute(query).fetchall()


def _run_pending_pipeline(
    pending_rows: list[Mapping[str, Any]],
    state_db: IngestStateDB,
    shard_store: OsuShardStore,
    cat_conn: sqlite3.Connection,
    *,
    workers: int,
    timeout_sec: float,
    batch_size: int,
    calc_batch_fn: Callable[[list[tuple[int, bytes]]], dict[int, dict[str, Any]]] | None,
    classify_batch_fn: Callable[
        [list[tuple[int, bytes, dict[str, dict[str, Any]]]]],
        tuple[dict[int, dict[str, float]], dict[int, str]],
    ]
    | None,
    use_tqdm: bool,
    heartbeat_seconds: float,
    counts: Counter[str],
) -> None:
    pool: TimedDifficultyPool | None = None
    if calc_batch_fn is None:
        pool = TimedDifficultyPool(workers=workers, timeout_sec=timeout_sec)
        pool.start()
        calc_batch_fn = pool.compute_batch

    classify_batch_fn = _resolve_classify_fn(classify_batch_fn)

    try:
        with ProgressTracker(
            "build",
            total=len(pending_rows),
            unit="map",
            use_tqdm=use_tqdm,
            heartbeat_seconds=heartbeat_seconds,
            logger=log,
        ) as bar:
            for start in range(0, len(pending_rows), batch_size):
                chunk = pending_rows[start : start + batch_size]
                _process_pending_chunk(
                    chunk, state_db, shard_store, cat_conn, calc_batch_fn, classify_batch_fn, counts
                )
                bar.update(len(chunk), ok=counts["computed"], quarantined=counts["quarantined"])
    finally:
        if pool is not None:
            pool.close()


def _resolve_status_synced_at(state_db: IngestStateDB) -> str:
    """Return ISO-8601 UTC timestamp of the latest status sync recorded in `state_db`."""
    row = state_db.conn.execute("SELECT MAX(updated_at) FROM crawl_checkpoints").fetchone()
    ts = float(row[0]) if row and row[0] is not None and float(row[0]) > 0 else None
    if ts is None:
        row2 = state_db.conn.execute("SELECT MAX(last_checked_at) FROM beatmaps").fetchone()
        if row2 and row2[0] is not None and float(row2[0]) > 0:
            ts = float(row2[0])
    dt = datetime.fromtimestamp(ts, tz=timezone.utc) if ts is not None else datetime.now(timezone.utc)
    return dt.replace(microsecond=0).strftime("%Y-%m-%dT%H:%M:%SZ")


def _write_catalog_sync_metadata(state_db: IngestStateDB, cat_conn: sqlite3.Connection) -> None:
    cat_conn.execute(
        """
        CREATE TABLE IF NOT EXISTS catalog_metadata (
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL
        )
        """
    )
    cat_conn.execute(
        """
        INSERT INTO catalog_metadata (key, value)
        VALUES ('status_synced_at', ?)
        ON CONFLICT(key) DO UPDATE SET value = excluded.value
        """,
        (_resolve_status_synced_at(state_db),),
    )


def build_catalog_incremental(
    state_db: IngestStateDB,
    shard_store: OsuShardStore,
    catalog_db_path: str | Path,
    *,
    workers: int = 4,
    timeout_sec: float = DEFAULT_CALC_TIMEOUT_SEC,
    batch_size: int = DEFAULT_BATCH_SIZE,
    limit: int | None = None,
    calc_batch_fn: Callable[[list[tuple[int, bytes]]], dict[int, dict[str, Any]]] | None = None,
    classify_batch_fn: Callable[
        [list[tuple[int, bytes, dict[str, dict[str, Any]]]]],
        tuple[dict[int, dict[str, float]], dict[int, str]],
    ]
    | None = None,
    finalize_journal_delete: bool = True,
    use_tqdm: bool = False,
    heartbeat_seconds: float = DEFAULT_HEARTBEAT_SECONDS,
) -> dict[str, int]:
    """Apply deletions, `status_dirty` fast-path updates, and full incremental compute+classify to `catalog_db_path`."""
    catalog_db_path = Path(catalog_db_path)
    cat_conn = _open_catalog_db(catalog_db_path)
    counts: Counter[str] = Counter()

    try:
        pruned = _prune_catalog_rows(state_db, cat_conn, catalog_db_path)
        if pruned:
            counts["pruned"] = pruned
        updated = _sync_status_dirty_rows(state_db, cat_conn)
        if updated:
            counts["status_updated"] = updated

        pending_rows = _query_pending_rows(state_db, limit)
        if pending_rows:
            _run_pending_pipeline(
                pending_rows,
                state_db,
                shard_store,
                cat_conn,
                workers=workers,
                timeout_sec=timeout_sec,
                batch_size=batch_size,
                calc_batch_fn=calc_batch_fn,
                classify_batch_fn=classify_batch_fn,
                use_tqdm=use_tqdm,
                heartbeat_seconds=heartbeat_seconds,
                counts=counts,
            )

        _write_catalog_sync_metadata(state_db, cat_conn)
        cat_conn.commit()
        _finalize_catalog_db(cat_conn, finalize_journal_delete)
    finally:
        cat_conn.close()

    return dict(counts)


def _load_variant_stats_for_beatmaps(
    cat_conn: sqlite3.Connection, beatmap_ids: list[str]
) -> dict[str, dict[str, dict[str, Any]]]:
    """Load NM/HD/HR/DT stats from normalized `beatmap_variants` joined with `beatmaps`."""
    if not beatmap_ids:
        return {}
    placeholders = ",".join("?" for _ in beatmap_ids)
    mod_placeholders = ",".join("?" for _ in STAT_MODS)
    rows = cat_conn.execute(
        f"""
        SELECT bv.beatmap_id, bv.mods, bv.star_rating,
               bv.pp, bv.pp_aim, bv.pp_speed, bv.pp_acc, bv.pp_flashlight,
               b.hp_drain, b.circle_size, b.od, b.ar,
               b.bpm, b.min_bpm, b.max_bpm, b.length_seconds, b.object_count, b.max_combo
        FROM beatmap_variants bv
        JOIN beatmaps b ON b.beatmap_id = bv.beatmap_id
        WHERE bv.beatmap_id IN ({placeholders}) AND bv.mods IN ({mod_placeholders})
        """,
        [*beatmap_ids, *STAT_MODS],
    ).fetchall()
    out: dict[str, dict[str, dict[str, Any]]] = {}
    for row in rows:
        bid, mods_str = str(row[0]), str(row[1])
        diff = SimpleCalcResult(
            stars=row[2],
            max_combo=row[17],
            pp=row[3],
            pp_aim=row[4],
            pp_speed=row[5],
            pp_acc=row[6],
            pp_flashlight=row[7],
        )
        base = {
            "hp_drain": row[8],
            "circle_size": row[9],
            "od": row[10],
            "ar": row[11],
            "bpm": row[12],
            "min_bpm": row[13],
            "max_bpm": row[14],
            "length_seconds": row[15],
            "object_count": row[16],
        }
        out.setdefault(bid, {})[mods_str] = build_variant_stats(base, diff, parse_mod_string(mods_str))
    return out


def _reclassify_chunk(
    chunk: list[tuple[str, int]],
    shard_store: OsuShardStore,
    cat_conn: sqlite3.Connection,
    classify_batch_fn: Callable[
        [list[tuple[int, bytes, dict[str, dict[str, Any]]]]],
        tuple[dict[int, dict[str, float]], dict[int, str]],
    ],
    counts: Counter[str],
) -> None:
    stats_by_bid = _load_variant_stats_for_beatmaps(cat_conn, [bid for bid, _ in chunk])
    clf_input: list[tuple[int, bytes, dict[str, dict[str, Any]]]] = []
    vid_by_bid: dict[int, int] = {}
    for bid_str, nm_vid in chunk:
        bid = int(bid_str)
        rec = shard_store.get(bid, verify_md5=False)
        if rec is None:
            counts["missing_shard"] += 1
            continue
        vid_by_bid[bid] = nm_vid
        clf_input.append((bid, rec.raw_bytes, stats_by_bid.get(bid_str, {})))

    preds_by_bid, clf_errors = classify_batch_fn(clf_input) if clf_input else ({}, {})
    for bid, probs in preds_by_bid.items():
        _upsert_prediction_ok(cat_conn, vid_by_bid[bid], probs)
        counts["classified"] += 1

    for bid, err in clf_errors.items():
        nm_vid = vid_by_bid[bid]
        cat_conn.execute(
            """
            INSERT INTO classifier_prediction_status (variant_id, status, error)
            VALUES (?, 'failed', ?)
            ON CONFLICT(variant_id) DO UPDATE SET status = 'failed', error = excluded.error
            """,
            (nm_vid, err),
        )
        counts["failed"] += 1

    cat_conn.commit()


def reclassify_catalog(
    shard_store: OsuShardStore,
    catalog_db_path: str | Path,
    *,
    only_missing: bool = False,
    batch_size: int = DEFAULT_BATCH_SIZE,
    limit: int | None = None,
    classify_batch_fn: Callable[
        [list[tuple[int, bytes, dict[str, dict[str, Any]]]]],
        tuple[dict[int, dict[str, float]], dict[int, str]],
    ]
    | None = None,
    finalize_journal_delete: bool = True,
    use_tqdm: bool = False,
    heartbeat_seconds: float = DEFAULT_HEARTBEAT_SECONDS,
) -> dict[str, int]:
    """Re-run NM1-NM5 predictions for catalog beatmaps from `OsuShardStore` without redoing `rosu-pp-py`."""
    cat_conn = _open_catalog_db(Path(catalog_db_path))
    counts: Counter[str] = Counter()
    try:
        where = (
            "WHERE bv.mods = 'NM' AND COALESCE(s.status, '') != 'ok'"
            if only_missing
            else "WHERE bv.mods = 'NM'"
        )
        sql = (
            "SELECT bv.beatmap_id, bv.variant_id FROM beatmap_variants bv "
            "LEFT JOIN classifier_prediction_status s ON s.variant_id = bv.variant_id "
            f"{where} ORDER BY bv.variant_id"
        )
        rows = (
            cat_conn.execute(sql + " LIMIT ?", (limit,)).fetchall()
            if limit is not None
            else cat_conn.execute(sql).fetchall()
        )
        if not rows:
            return dict(counts)

        classify_batch_fn = _resolve_classify_fn(classify_batch_fn)

        targets = [(str(r[0]), int(r[1])) for r in rows]
        with ProgressTracker(
            "reclassify",
            total=len(targets),
            unit="map",
            use_tqdm=use_tqdm,
            heartbeat_seconds=heartbeat_seconds,
            logger=log,
        ) as bar:
            for start in range(0, len(targets), batch_size):
                chunk = targets[start : start + batch_size]
                _reclassify_chunk(chunk, shard_store, cat_conn, classify_batch_fn, counts)
                bar.update(len(chunk), ok=counts["classified"], failed=counts["failed"])

        _finalize_catalog_db(cat_conn, finalize_journal_delete)
    finally:
        cat_conn.close()

    return dict(counts)
