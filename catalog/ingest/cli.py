"""Unified CLI for osu!standard beatmap catalog syncing, fetching, incremental building, and quarantine inspection.

Usage (from repository root):
    python -m catalog.ingest.cli sync --mode initial
    python -m catalog.ingest.cli sync --mode monthly
    python -m catalog.ingest.cli fetch --max-sets 500
    python -m catalog.ingest.cli build --db catalog/recommender_next.db
    python -m catalog.ingest.cli reclassify --db catalog/recommender.db
    python -m catalog.ingest.cli status
    python -m catalog.ingest.cli quarantine --limit 25
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path

from catalog.ingest.api_sync import OsuApiV2Client, sync_initial, sync_monthly
from catalog.ingest.fetcher import fetch_pending_beatmaps
from catalog.ingest.incremental_builder import (
    DEFAULT_BATCH_SIZE,
    DEFAULT_CALC_TIMEOUT_SEC,
    build_catalog_incremental,
    reclassify_catalog,
)
from catalog.ingest.progress import (
    DEFAULT_HEARTBEAT_SECONDS,
    setup_ingest_logging,
    should_use_tqdm,
)
from catalog.ingest.shard_store import DEFAULT_NUM_SHARDS, OsuShardStore
from catalog.ingest.state_db import IngestStateDB

PROJECT_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_STORE_DIR = PROJECT_ROOT / "catalog/store"
DEFAULT_CATALOG_DB = PROJECT_ROOT / "catalog/recommender_next.db"
DEFAULT_RECLASSIFY_DB = PROJECT_ROOT / "catalog/recommender.db"
STATE_DB_FILENAME = "ingest_state.db"


def _open_stores(store_dir: Path, num_shards: int = DEFAULT_NUM_SHARDS) -> tuple[IngestStateDB, OsuShardStore]:
    state_db = IngestStateDB(store_dir / STATE_DB_FILENAME)
    shard_store = OsuShardStore(store_dir / "shards", num_shards=num_shards)
    return state_db, shard_store


def _configure_progress(args: argparse.Namespace) -> bool:
    """Configure rotating file + TTY-aware console logging and return whether `tqdm` should be active."""
    use_tqdm = should_use_tqdm(no_progress=args.no_progress)
    setup_ingest_logging(args.store_dir, args.command, use_tqdm=use_tqdm)
    return use_tqdm


def cmd_sync(args: argparse.Namespace) -> None:
    use_tqdm = _configure_progress(args)
    state_db = IngestStateDB(args.store_dir / STATE_DB_FILENAME)
    try:
        api = OsuApiV2Client(env_path=PROJECT_ROOT / ".env")
        if args.mode == "initial":
            res = sync_initial(
                state_db,
                api,
                status=args.status,
                sort=args.sort,
                max_pages=args.max_pages,
                use_tqdm=use_tqdm,
                heartbeat_seconds=args.log_heartbeat,
            )
        else:
            res = sync_monthly(
                state_db,
                api,
                overlap_hours=args.overlap_hours,
                graveyard_sweep_fraction=args.graveyard_sweep_fraction,
                max_pages_per_pass=args.max_pages,
                max_graveyard_sweep=args.max_graveyard_sweep,
                use_tqdm=use_tqdm,
                heartbeat_seconds=args.log_heartbeat,
            )
        print(json.dumps(res, indent=2))
    finally:
        state_db.close()


def cmd_fetch(args: argparse.Namespace) -> None:
    use_tqdm = _configure_progress(args)
    state_db, shard_store = _open_stores(args.store_dir, args.shards)
    try:
        summary = fetch_pending_beatmaps(
            state_db,
            shard_store,
            max_sets=args.max_sets,
            use_official_primary=not args.no_official,
            official_daily_cap=args.official_daily_cap,
            use_tqdm=use_tqdm,
            heartbeat_seconds=args.log_heartbeat,
        )
        shard_store.checkpoint_all()
        print(
            json.dumps(
                {
                    "sets_processed": summary.sets_processed,
                    "diffs_stored": summary.diffs_stored,
                    "diffs_stale_unresolved": summary.diffs_stale_unresolved,
                    "diffs_missing_404": summary.diffs_missing_404,
                    "diffs_failed": summary.diffs_failed,
                    "bytes_downloaded": summary.bytes_downloaded,
                    "stored_by_source": dict(summary.stored_by_source),
                },
                indent=2,
            )
        )
    finally:
        shard_store.close()
        state_db.close()


def cmd_build(args: argparse.Namespace) -> None:
    use_tqdm = _configure_progress(args)
    state_db, shard_store = _open_stores(args.store_dir, args.shards)
    try:
        res = build_catalog_incremental(
            state_db,
            shard_store,
            args.db,
            workers=args.workers,
            timeout_sec=args.timeout,
            batch_size=args.batch_size,
            limit=args.limit,
            use_tqdm=use_tqdm,
            heartbeat_seconds=args.log_heartbeat,
        )
        print(json.dumps(res, indent=2))
    finally:
        shard_store.close()
        state_db.close()


def cmd_reclassify(args: argparse.Namespace) -> None:
    use_tqdm = _configure_progress(args)
    shard_store = OsuShardStore(args.store_dir / "shards", num_shards=args.shards)
    try:
        res = reclassify_catalog(
            shard_store,
            args.db,
            only_missing=args.only_missing,
            batch_size=args.batch_size,
            limit=args.limit,
            use_tqdm=use_tqdm,
            heartbeat_seconds=args.log_heartbeat,
        )
        print(json.dumps(res, indent=2))
    finally:
        shard_store.close()


def cmd_status(args: argparse.Namespace) -> None:
    state_db, shard_store = _open_stores(args.store_dir, args.shards)
    try:
        payload = {
            "state": state_db.summary(),
            "shards": shard_store.stats(),
        }
        print(json.dumps(payload, indent=2))
    finally:
        shard_store.close()
        state_db.close()


def cmd_quarantine(args: argparse.Namespace) -> None:
    state_db = IngestStateDB(args.store_dir / STATE_DB_FILENAME)
    try:
        if args.requeue:
            sql = """
                UPDATE beatmaps SET
                    compute_state = 'pending',
                    quarantine_reason = NULL,
                    quarantine_detail = NULL,
                    quarantined_at = NULL
                WHERE compute_state = 'quarantined'
            """
            params: tuple[object, ...] = (args.reason,) if args.reason else ()
            if args.reason:
                sql += " AND quarantine_reason = ?"
            cur = state_db.conn.execute(sql, params)
            state_db.conn.commit()
            print(f"Requeued {cur.rowcount:,} quarantined beatmaps.")
            return

        counts = dict(
            state_db.conn.execute(
                """
                SELECT COALESCE(quarantine_reason, 'unknown'), COUNT(*)
                FROM beatmaps
                WHERE compute_state = 'quarantined'
                GROUP BY quarantine_reason
                ORDER BY COUNT(*) DESC
                """
            ).fetchall()
        )
        where = "WHERE compute_state = 'quarantined'"
        params: list[object] = []
        if args.reason:
            where += " AND quarantine_reason = ?"
            params.append(args.reason)
        params.append(args.limit)
        samples = [
            dict(r)
            for r in state_db.conn.execute(
                f"""
                SELECT beatmap_id, beatmapset_id, status, year, quarantine_reason, quarantine_detail, quarantined_at
                FROM beatmaps
                {where}
                ORDER BY quarantined_at DESC
                LIMIT ?
                """,
                params,
            ).fetchall()
        ]
        print(json.dumps({"counts": counts, "samples": samples}, indent=2))
    finally:
        state_db.close()


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="Unified osu!standard catalog ingest & monthly sync CLI")
    p.add_argument("--store-dir", type=Path, default=DEFAULT_STORE_DIR, help="Directory holding ingest_state.db and shards/")
    p.add_argument("--shards", type=int, default=DEFAULT_NUM_SHARDS, help="Number of SQLite .osu shards (default 16)")
    p.add_argument("--no-progress", action="store_true", help="Disable interactive tqdm bars and emit periodic INFO log lines to stderr")
    p.add_argument(
        "--log-heartbeat",
        type=float,
        default=DEFAULT_HEARTBEAT_SECONDS,
        help="Seconds between periodic INFO heartbeat log lines (default 60)",
    )
    sub = p.add_subparsers(dest="command", required=True)

    p_sync = sub.add_parser("sync", help="Stage 1: osu! API v2 discovery (initial) or monthly incremental sync")
    p_sync.add_argument("--mode", choices=("initial", "monthly"), required=True)
    p_sync.add_argument("--status", default="any")
    p_sync.add_argument("--sort", default="updated_asc")
    p_sync.add_argument("--max-pages", type=int, default=None)
    p_sync.add_argument("--overlap-hours", type=int, default=48)
    p_sync.add_argument("--graveyard-sweep-fraction", type=float, default=1.0 / 12.0)
    p_sync.add_argument("--max-graveyard-sweep", type=int, default=None)
    p_sync.set_defaults(func=cmd_sync)

    p_fetch = sub.add_parser("fetch", help="Stage 2: concurrent 2-host direct .osu fetcher into compressed SQLite shards")
    p_fetch.add_argument("--max-sets", type=int, default=None)
    p_fetch.add_argument(
        "--no-official",
        action="store_true",
        help="Disable osu.ppy.sh/osu as a primary worker and use osu.direct only",
    )
    p_fetch.add_argument("--official-daily-cap", type=int, default=None)
    p_fetch.set_defaults(func=cmd_fetch)

    p_build = sub.add_parser("build", help="Stage 3: incremental catalog DB + NM1-NM5 builder with quarantine")
    p_build.add_argument("--db", type=Path, default=DEFAULT_CATALOG_DB)
    p_build.add_argument("--workers", type=int, default=4)
    p_build.add_argument("--timeout", type=float, default=DEFAULT_CALC_TIMEOUT_SEC)
    p_build.add_argument("--batch-size", type=int, default=DEFAULT_BATCH_SIZE)
    p_build.add_argument("--limit", type=int, default=None)
    p_build.set_defaults(func=cmd_build)

    p_reclf = sub.add_parser("reclassify", help="Re-run NM1-NM5 classifier predictions from shards without recomputing SR/PP")
    p_reclf.add_argument("--db", type=Path, default=DEFAULT_RECLASSIFY_DB)
    p_reclf.add_argument("--only-missing", action="store_true", help="Only classify maps whose status is not 'ok'")
    p_reclf.add_argument("--batch-size", type=int, default=DEFAULT_BATCH_SIZE)
    p_reclf.add_argument("--limit", type=int, default=None)
    p_reclf.set_defaults(func=cmd_reclassify)

    p_status = sub.add_parser("status", help="Show ingest_state.db and shard storage summary")
    p_status.set_defaults(func=cmd_status)

    p_q = sub.add_parser("quarantine", help="Inspect or requeue quarantined beatmaps")
    p_q.add_argument("--reason", default=None)
    p_q.add_argument("--limit", type=int, default=25)
    p_q.add_argument("--requeue", action="store_true", help="Reset matching quarantined rows back to compute_state='pending'")
    p_q.set_defaults(func=cmd_quarantine)

    return p


def main(argv: list[str] | None = None) -> None:
    parser = build_parser()
    args = parser.parse_args(argv)
    args.func(args)


if __name__ == "__main__":
    main()
