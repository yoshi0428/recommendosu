"""
Build the split recommender databases from the .osu files under data/<Status>/<Year>/:

  1. Immutable catalog DB (--db, default catalog/dummy.db):
     beatmaps, beatmap_variants, variant_predictions, classifier_prediction_status.
     Checkpointed and switched back to DELETE journal mode on completion so it is
     a self-contained file safe to mount read-only.
  2. Mutable app DB (--app-db, default catalog/app.db):
     sessions, oauth_tokens, oauth_states, feedback_events, scores (+ indexes),
     played_beatmaps, played_beatmaps_sync, discord_links (idempotent — existing
     user data is preserved; pass --no-app-db to skip touching it).

One pass:

    1. Scan each .osu file (md5, mode, BeatmapID). Non-osu!standard files are
       dropped here, before any difficulty calculation.
    2. Find the real beatmap ID of each file (see beatmap_id_resolution.py).
       Files with a missing, 0/-1 or shared BeatmapID go through the manual
       overrides CSV, then a seed database, then the osu! API checksum lookup.
       A file without a result is logged and not inserted.
    3. Calculate all the mod variants in worker processes. Insert each file in
       its own SAVEPOINT, so that one bad file cannot roll back the rest of a
       batch.

Each file that needed an ID search, was skipped, or failed goes into
populate_logs/populate_<timestamp>.csv.

Usage (from the project root):

    # First, check the ID search. Nothing is written to a database.
    python -m catalog.db_setup.populate --resolve-only --seed-db catalog/dummy.db

    # Build a fresh catalog DB and initialize app.db alongside it.
    python -m catalog.db_setup.populate \
        --db catalog/fresh.db \
        --app-db catalog/app.db \
        --seed-db catalog/dummy.db

"""

import argparse
import sqlite3
from concurrent.futures import ProcessPoolExecutor
from datetime import datetime
from pathlib import Path

from tqdm import tqdm

from catalog.db_setup.beatmap_id_resolution import (
    DEFAULT_OVERRIDES_PATH,
    LOG_FIELDS,
    ChecksumLookup,
    load_overrides,
    load_seed,
    resolve_beatmap_ids,
    scan_osu_files,
    write_log,
)
from catalog.db_setup.beatmap_mods import calculate_difficulty
from catalog.db_setup.db_insertion import (
    insert_base_beatmap,
    insert_variant,
)
from catalog.db_setup.db_table_creation import (
    create_app_tables,
    create_catalog_tables,
)
from catalog.db_setup.parser import parse_osu_file
from catalog.db_setup.star_calculator import VersionAwareOsuCalculator

PROJECT_ROOT = Path(__file__).resolve().parents[2]
DATABASE_PATH = PROJECT_ROOT / "catalog/dummy.db"
APP_DATABASE_PATH = PROJECT_ROOT / "catalog/app.db"
ROOT_DIR = PROJECT_ROOT / "catalog/data"
LOG_DIR = Path(__file__).resolve().parent / "populate_logs"
API_CACHE_PATH = LOG_DIR / "api_lookup_cache.json"
NUM_WORKERS = 8
BATCH_SIZE = 2500

# The variants to store for each map: variant name -> mods.
# Keep in sync with Mods.MOD_COMBINATIONS in shared/.../Mods.java.
MOD_VARIANTS = {
    "NM": [],
    "HD": ["HD"],
    "HR": ["HR"],
    "DT": ["DT"],
    "EZ": ["EZ"],
    "HT": ["HT"],
    "FL": ["FL"],
    "HDHR": ["HD", "HR"],
    "HDDT": ["HD", "DT"],
    "HDHRDT": ["HD", "HR", "DT"],
    "HRDT": ["HR", "DT"],
    "EZDT": ["EZ", "DT"],
    "EZHD": ["EZ", "HD"],
    "EZHT": ["EZ", "HT"],
    "HDHT": ["HD", "HT"],
    "HRHT": ["HR", "HT"],
    "HDHRFL": ["HD", "HR", "FL"],
    "HDFL": ["HD", "FL"],
    "HRFL": ["HR", "FL"],
    "DTFL": ["DT", "FL"],
}

_worker_calculator = None


def init_worker():
    """Initialize one process-local `VersionAwareOsuCalculator` per pool worker.

    Avoids re-initializing the .NET runtime and decoder per beatmap.

    Returns:
        None
    """
    global _worker_calculator
    _worker_calculator = VersionAwareOsuCalculator()


def process_difficulty(file_path):
    """Calculate difficulty and pp across all `MOD_VARIANTS` for one `.osu` file.

    Runs inside worker processes without accessing SQLite.

    Args:
        file_path (str | Path): Local path to the `.osu` file.

    Returns:
        dict[str, object]: Dict with `"success"` (`bool`) and `"file_path"`.
            On success, includes `"variant_results"` mapping variant name to
            `(mods, CalculationResult)`. On failure, includes `"failed_variant"`.
    """
    variant_results = {}
    for variant_name, mods in MOD_VARIANTS.items():
        result = calculate_difficulty(file_path, mods, _worker_calculator)

        if result is None:
            return {
                "success": False,
                "file_path": file_path,
                "failed_variant": variant_name,
            }

        variant_results[variant_name] = (mods, result)

    return {
        "success": True,
        "file_path": file_path,
        "variant_results": variant_results,
    }


def make_api_client():
    """Create and authenticate an `AppOsuAPIClient` for checksum lookups.

    Returns:
        AppOsuAPIClient: Authenticated osu! API v2 client.

    Raises:
        ValueError: If `OSU_CLIENT_ID` or `OSU_CLIENT_SECRET` is missing.
        httpx.HTTPError: If OAuth authentication fails.
    """
    # Import it only here, because AppOsuAPIClient needs the credentials in .env.
    from catalog.db_setup.osu_api import AppOsuAPIClient as OsuAPIClient

    client = OsuAPIClient()
    client.authenticate()
    return client


def insert_file(conn, file_path, result, resolution):
    """Parse and insert one beatmap and all its mod variants inside a `SAVEPOINT`.

    Args:
        conn (sqlite3.Connection): Open catalog SQLite connection.
        file_path (str | Path): Path to the `.osu` file under `<Status>/<Year>/`.
        result (Mapping[str, object]): Worker output from `process_difficulty()`.
        resolution (Mapping[str, object]): Resolved IDs/AR/MD5 dict from
            `resolve_beatmap_ids()` (with `"md5"` attached).

    Returns:
        str: Outcome message: `"inserted"`, `"skipped: ..."`, or `"failed: ..."`.
    """
    if not result["success"]:
        return f"failed: difficulty calculation ({result['failed_variant']})"

    try:
        beatmap_data = parse_osu_file(file_path)
    except Exception as exc:
        return f"failed: parser error {type(exc).__name__}: {exc}"

    if beatmap_data is None:
        return "skipped: parser rejected file (not osu!standard)"

    beatmap_id = str(resolution["beatmap_id"])
    beatmapset_id = resolution["beatmapset_id"] or beatmap_data["beatmapset_id"]
    beatmap_data["beatmap_id"] = beatmap_id
    beatmap_data["beatmapset_id"] = beatmapset_id

    if beatmap_data["ar"] is None:
        # File formats from before AR: osu! uses OD as AR.
        beatmap_data["ar"] = resolution["ar"] if resolution["ar"] is not None else beatmap_data["od"]

    # Directory convention is <data_dir>/<Status>/<Year ...>/<file>.osu; year and status are not in .osu headers.
    path = Path(file_path)
    year = int(path.parent.name.split()[0])
    status = path.parent.parent.name.lower()

    if not conn.in_transaction:
        conn.execute("BEGIN")

    # Per-file SAVEPOINT rolls back only this map on constraint/DB errors, preserving the surrounding batch.
    conn.execute("SAVEPOINT beatmap")

    try:
        insert_base_beatmap(conn, beatmap_data, resolution["md5"], year, status)
        for mods, difficulty_result in result["variant_results"].values():
            insert_variant(conn, beatmap_id, beatmapset_id, year, status, mods, beatmap_data, difficulty_result)
    except Exception as exc:
        conn.execute("ROLLBACK TO beatmap")
        conn.execute("RELEASE beatmap")
        return f"failed: insert {type(exc).__name__}: {exc}"

    conn.execute("RELEASE beatmap")

    return "inserted"


def initialize_app_database(app_db_path):
    """Create or ensure all runtime tables in the mutable app database (`WAL` + foreign keys).

    Args:
        app_db_path (str | Path): Destination SQLite path for `app.db`.

    Returns:
        None

    Raises:
        sqlite3.Error: If opening or initializing the database fails.
    """
    app_db_path = Path(app_db_path)
    app_db_path.parent.mkdir(parents=True, exist_ok=True)
    app_conn = sqlite3.connect(app_db_path)
    try:
        app_conn.execute("PRAGMA journal_mode = WAL")
        app_conn.execute("PRAGMA foreign_keys = ON")
        create_app_tables(app_conn)
    finally:
        app_conn.close()


def _build_log_row(header, outcome, log_rows, resolutions):
    """Build a final populate-log row merging resolution metadata and insertion outcome."""
    base = log_rows.get(header["md5"])
    row = dict(base) if base else dict.fromkeys(LOG_FIELDS, "")
    resolution = resolutions.get(header["md5"], {})
    row.update(
        file=header["path"],
        md5=header["md5"],
        file_beatmap_id=header["file_beatmap_id"] or "",
        beatmap_id=row["beatmap_id"] or resolution.get("beatmap_id", ""),
        outcome=outcome or row["outcome"],
    )
    if not row["source"] and resolution:
        row["source"] = "file"
    return row


def _insert_tasks(conn, tasks, resolutions, log_rows, final_rows, workers):
    """Run difficulty calculation workers and insert all resolved beatmaps into `conn`."""
    if not tasks:
        return 0, 0

    if workers == 1:
        init_worker()
        results_iter = map(process_difficulty, [h["path"] for h in tasks])
        executor = None
    else:
        print(f"Starting {workers} difficulty workers...")
        executor = ProcessPoolExecutor(max_workers=workers, initializer=init_worker)
        # chunksize=1 keeps heavy marathon maps from stalling a worker behind a large static chunk.
        results_iter = executor.map(process_difficulty, [h["path"] for h in tasks], chunksize=1)

    inserted = 0
    failed = 0
    try:
        for processed, (header, result) in enumerate(
            tqdm(zip(tasks, results_iter), total=len(tasks), desc="Processing beatmaps"), start=1
        ):
            outcome = insert_file(conn, header["path"], result, resolutions[header["md5"]])

            if outcome == "inserted":
                inserted += 1
                if header["md5"] in log_rows:
                    final_rows.append(_build_log_row(header, outcome, log_rows, resolutions))
            else:
                failed += 1
                final_rows.append(_build_log_row(header, outcome, log_rows, resolutions))
                print(f"\n{outcome}: {header['path']}")

            if processed % BATCH_SIZE == 0:
                conn.commit()
                print(f"\nProgress: {processed:,}/{len(tasks):,} | inserted={inserted:,} | failed={failed:,}")
    finally:
        if executor is not None:
            executor.shutdown(wait=True)

    return inserted, failed


def populate_databases(
    db_path=DATABASE_PATH,
    app_db_path=APP_DATABASE_PATH,
    data_dir=ROOT_DIR,
    seed_db=None,
    overrides_path=DEFAULT_OVERRIDES_PATH,
    api_cache_path=API_CACHE_PATH,
    resolve_only=False,
    workers=NUM_WORKERS,
    log_dir=LOG_DIR,
):
    """Run the scan -> ID resolution -> catalog population -> app DB setup pipeline.

    Args:
        db_path (str | Path): Output path for the immutable catalog SQLite DB.
        app_db_path (str | Path | None): Output path for the mutable app DB, or
            `None` to skip creating/updating it.
        data_dir (str | Path): Root directory containing `<Status>/<Year>/` `.osu` files.
        seed_db (str | Path | None): Optional existing catalog DB opened read-only
            to reuse MD5 -> ID mappings.
        overrides_path (str | Path | None): Manual overrides CSV path.
        api_cache_path (str | Path): JSON cache file for osu! API checksum lookups.
        resolve_only (bool): If `True`, only scan, resolve IDs, and write the CSV log.
        workers (int): Worker process count for difficulty calculations (`1` = in-process).
        log_dir (str | Path): Directory where timestamped CSV logs are written.

    Returns:
        dict[str, int]: Summary counts with keys `"standard"`, `"rejected"`,
            `"inserted"`, and `"failed"`.

    Raises:
        ValueError: If `app_db_path` resolves to the same file as `db_path`.
        FileNotFoundError: If `overrides_path` is provided but does not exist.
        sqlite3.Error: If SQLite database operations fail.
    """
    db_path = Path(db_path)
    app_db_path = Path(app_db_path) if app_db_path is not None else None
    if app_db_path is not None and app_db_path.resolve() == db_path.resolve():
        raise ValueError("--db (catalog) and --app-db (mutable runtime state) must be separate database files")

    log_path = Path(log_dir) / f"populate_{datetime.now():%Y%m%d-%H%M%S}{'_resolve_only' if resolve_only else ''}.csv"

    # 1. Scan
    headers = scan_osu_files(data_dir)
    standard = [h for h in headers if h["mode"] == 0]
    print(f"Found {len(headers):,} .osu files, {len(standard):,} osu!standard.")

    # 2. Find the IDs
    seed = {}
    if seed_db is not None:
        seed_conn = sqlite3.connect(f"file:{seed_db}?mode=ro", uri=True)
        seed = load_seed(seed_conn)
        seed_conn.close()
        print(f"Seed DB: {len(seed):,} known md5s from {seed_db}")

    overrides = load_overrides(overrides_path)
    lookup = ChecksumLookup(api_cache_path, make_api_client)
    resolutions, log_rows = resolve_beatmap_ids(standard, lookup, overrides, seed)
    for md5, resolution in resolutions.items():
        resolution["md5"] = md5

    tasks = [h for h in standard if h["md5"] in resolutions]
    rejected = [h for h in standard if h["md5"] not in resolutions]
    print(f"Resolved {len(tasks):,} files, rejected {len(rejected):,} (see log).")

    final_rows = [_build_log_row(h, None, log_rows, resolutions) for h in rejected]

    if resolve_only:
        final_rows += [_build_log_row(h, "resolved", log_rows, resolutions) for h in tasks if h["md5"] in log_rows]
        write_log(final_rows, log_path)
        print(f"\nLog: {log_path}")
        return {"standard": len(standard), "rejected": len(rejected), "inserted": 0, "failed": 0}

    # 3. Calculate + insert into the immutable catalog DB
    db_path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(db_path)
    # Tune SQLite for offline bulk ingestion; negative cache_size (-200000) sets ~200 MiB in KiB.
    conn.execute("PRAGMA journal_mode = WAL")
    conn.execute("PRAGMA synchronous = NORMAL")
    conn.execute("PRAGMA temp_store = MEMORY")
    conn.execute("PRAGMA cache_size = -200000")

    create_catalog_tables(conn)

    try:
        inserted, failed = _insert_tasks(conn, tasks, resolutions, log_rows, final_rows, workers)
        conn.commit()
        # Flush WAL and switch to DELETE mode so the catalog DB is a single
        # self-contained file safe for read-only mounts and stable cache stats.
        conn.execute("PRAGMA wal_checkpoint(TRUNCATE)")
        conn.execute("PRAGMA journal_mode = DELETE")

    finally:
        conn.close()
        write_log(final_rows, log_path)

    # 4. Initialize the separate mutable app DB (idempotent if it already exists)
    if app_db_path is not None:
        initialize_app_database(app_db_path)

    print()
    print("=" * 60)
    print("Processing complete")
    print("=" * 60)
    print(f"Catalog DB:         {db_path}")
    print(f"App DB:             {app_db_path if app_db_path is not None else '(skipped)'}")
    print(f"osu!standard files: {len(standard):,}")
    print(f"Rejected (ID):      {len(rejected):,}")
    print(f"Inserted:           {inserted:,}")
    print(f"Failed:             {failed:,}")
    print(f"\nLog: {log_path}")
    return {"standard": len(standard), "rejected": len(rejected), "inserted": inserted, "failed": failed}


def main():
    """Parse CLI arguments and run `populate_databases()`.

    Returns:
        None

    Raises:
        ValueError: If `--db` and `--app-db` point to the same file.
        FileNotFoundError: If `--overrides` does not exist.
    """
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--db", type=Path, default=DATABASE_PATH, help="immutable catalog database to populate")
    parser.add_argument(
        "--app-db",
        type=Path,
        default=APP_DATABASE_PATH,
        help=f"mutable app database to initialize (default {APP_DATABASE_PATH.name})",
    )
    parser.add_argument(
        "--no-app-db",
        action="store_true",
        help="only build the catalog database (--db); do not create/touch --app-db",
    )
    parser.add_argument("--data", type=Path, default=ROOT_DIR, help="root of the <Status>/<Year>/ .osu folders")
    parser.add_argument(
        "--seed-db",
        type=Path,
        default=None,
        help="an existing database with IDs to use again (opened read-only). This saves API lookups.",
    )
    parser.add_argument("--overrides", type=Path, default=DEFAULT_OVERRIDES_PATH, help="manual md5 -> ID CSV")
    parser.add_argument("--api-cache", type=Path, default=API_CACHE_PATH)
    parser.add_argument("--resolve-only", action="store_true", help="scan + find IDs + log. Do not touch --db or --app-db.")
    parser.add_argument("--workers", type=int, default=NUM_WORKERS)
    args = parser.parse_args()

    populate_databases(
        db_path=args.db.expanduser(),
        app_db_path=None if args.no_app_db else args.app_db.expanduser(),
        data_dir=args.data.expanduser(),
        seed_db=args.seed_db.expanduser() if args.seed_db is not None else None,
        overrides_path=args.overrides.expanduser(),
        api_cache_path=args.api_cache.expanduser(),
        resolve_only=args.resolve_only,
        workers=args.workers,
    )


if __name__ == "__main__":
    main()
