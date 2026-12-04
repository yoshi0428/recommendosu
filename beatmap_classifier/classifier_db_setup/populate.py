"""
Build classifier SQLite databases from slot-named .osu folders.

By default, populates BOTH databases in a single deduplicated pass:
  - beatmap_classifier/curated_collection.db  <- data/curated/<SLOT>/   (cleans multi-slot maps)
  - beatmap_classifier/expanded_collection.db <- data/expanded/<SLOT>/  (keeps multi-slot maps)

Identical .osu files (matched by MD5 across folders and across both collections)
are parsed and difficulty-calculated once, then inserted into every target
database that references them.

    python -m beatmap_classifier.classifier_db_setup.populate

For a single custom database, pass --db and/or --data-dir (and optionally
--keep-multicategory).
"""

import argparse
from collections import defaultdict
from concurrent.futures import ProcessPoolExecutor
from dataclasses import dataclass
import hashlib
import os
import sqlite3
from pathlib import Path

from tqdm import tqdm

from beatmap_classifier.classifier_db_setup.db_insertion import (
    BEATMAP_COLUMNS,
    insert_base_beatmap,
    insert_tournament_prediction,
    insert_variant,
)
from beatmap_classifier.classifier_db_setup.db_table_creation import create_tables
from beatmap_recommender.recommender_db_setup.beatmap_mods import calculate_difficulty
from beatmap_recommender.recommender_db_setup.parser import parse_osu_file
from beatmap_recommender.recommender_db_setup.star_calculator import VersionAwareOsuCalculator

CLASSIFIER_DIR = Path(__file__).resolve().parents[1]
CURATED_DB = CLASSIFIER_DIR / "curated_collection.db"
EXPANDED_DB = CLASSIFIER_DIR / "expanded_collection.db"
CURATED_DIR = CLASSIFIER_DIR / "data/curated"
EXPANDED_DIR = CLASSIFIER_DIR / "data/expanded"
VIEW_MULTICATEGORY_SQL = CLASSIFIER_DIR / "view_multicategory_maps.sql"
CLEAN_MULTICATEGORY_SQL = CLASSIFIER_DIR / "clean_multicategory_maps.sql"

NUM_WORKERS = 8
BATCH_SIZE = 2500

# The variants to store for each map: variant name -> mods.
MOD_VARIANTS = {
    "NM": [],
    "HD": ["HD"],
    "HR": ["HR"],
    "DT": ["DT"],
}

_worker_calculator = None


@dataclass(frozen=True)
class CollectionTarget:
    name: str
    db_path: Path
    data_dir: Path
    keep_multicategory: bool


def init_worker():
    """Create one OsuCalculator per worker process."""
    global _worker_calculator
    _worker_calculator = VersionAwareOsuCalculator()


def process_beatmap(file_path):
    """
    Parse one .osu file and calculate difficulty for all MOD_VARIANTS.
    Runs in worker processes (no DB access) and returns only the compact fields
    needed for DB insertion.
    """
    try:
        beatmap_data = parse_osu_file(file_path)
    except Exception as e:
        return {"success": False, "file_path": file_path, "reason": f"parse error: {e}"}

    if beatmap_data is None:
        return {"success": False, "file_path": file_path, "reason": "not osu!standard"}

    # Old .osu files omit ApproachRate; osu! uses OD as AR.
    if beatmap_data["ar"] is None:
        beatmap_data["ar"] = beatmap_data["od"]

    variant_results = {}
    for variant_name, mods in MOD_VARIANTS.items():
        result = calculate_difficulty(file_path, mods, _worker_calculator)
        if result is None:
            return {"success": False, "file_path": file_path, "reason": "difficulty failed"}
        variant_results[variant_name] = (mods, result)

    # Strip hit_objects/vectors before returning across IPC.
    base_data = {col: beatmap_data[col] for col in BEATMAP_COLUMNS}
    return {
        "success": True,
        "file_path": file_path,
        "base_data": base_data,
        "variant_results": variant_results,
    }


def _open_target_db(db_path):
    db_path = Path(db_path)
    db_path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(db_path)
    conn.execute("PRAGMA journal_mode = WAL")
    conn.execute("PRAGMA synchronous = NORMAL")
    conn.execute("PRAGMA temp_store = MEMORY")
    conn.execute("PRAGMA cache_size = -200000")
    create_tables(conn)
    return conn


def _scan_targets(targets):
    """
    Walk every target's data_dir and deduplicate identical .osu files by MD5.

    Return:
      - representative_paths: list[str] of unique .osu files to calculate once
      - refs_by_path: {representative_path: [(target_idx, beatmap_id, slot_label), ...]}
      - file_counts: list[int] of raw .osu files discovered per target
    """
    md5_to_path = {}
    representative_paths = []
    refs_by_path = defaultdict(list)
    file_counts = [0] * len(targets)

    for t_idx, target in enumerate(targets):
        root_dir = Path(target.data_dir)
        if not root_dir.exists():
            print(f"[{target.name}] WARNING: directory does not exist: {root_dir}")
            continue

        osu_files = sorted(
            os.path.join(dirpath, filename)
            for dirpath, _, filenames in os.walk(root_dir)
            for filename in filenames
            if filename.lower().endswith(".osu")
        )
        file_counts[t_idx] = len(osu_files)
        for file_path in osu_files:
            digest = hashlib.md5(Path(file_path).read_bytes()).hexdigest()
            rep = md5_to_path.get(digest)
            if rep is None:
                rep = file_path
                md5_to_path[digest] = rep
                representative_paths.append(rep)
            # downloader_backoff.py saves each map as <beatmap_id>.osu. Use that
            # stem instead of BeatmapID in the file (which can be missing or 0).
            beatmap_id = Path(file_path).stem
            slot_label = os.path.basename(os.path.dirname(file_path))
            refs_by_path[rep].append((t_idx, beatmap_id, slot_label))

    return representative_paths, refs_by_path, file_counts


def populate_targets(targets, num_workers=NUM_WORKERS):
    """Populate all CollectionTarget databases in one deduplicated pass."""
    conns = [_open_target_db(t.db_path) for t in targets]
    stats = [
        {"files": 0, "inserted": 0, "skipped": 0, "failed_variants": 0, "multicategory": 0}
        for _ in targets
    ]

    try:
        print("Scanning and deduplicating .osu files across targets...")
        unique_paths, refs_by_path, file_counts = _scan_targets(targets)
        total_files = sum(file_counts)
        for t, s, cnt in zip(targets, stats, file_counts):
            s["files"] = cnt
            print(f"  {t.name:10s}: {cnt:6,d} files -> {t.db_path} (multicategory={'keep' if t.keep_multicategory else 'remove'})")
        print(f"Total files: {total_files:,} -> {len(unique_paths):,} unique .osu files to compute.")

        if unique_paths:
            if num_workers == 1:
                init_worker()
                results_iter = map(process_beatmap, unique_paths)
                executor = None
            else:
                print(f"Starting {num_workers} difficulty workers...")
                executor = ProcessPoolExecutor(max_workers=num_workers, initializer=init_worker)
                results_iter = executor.map(process_beatmap, unique_paths, chunksize=1)

            try:
                for processed, result in enumerate(
                    tqdm(results_iter, total=len(unique_paths), desc="Processing unique beatmaps"),
                    start=1,
                ):
                    refs = refs_by_path[result["file_path"]]
                    if not result["success"]:
                        is_diff_fail = result.get("reason") == "difficulty failed"
                        for t_idx, _, _ in refs:
                            stats[t_idx]["skipped"] += 1
                            if is_diff_fail:
                                stats[t_idx]["failed_variants"] += 1
                        continue

                    base_data = result["base_data"]
                    variant_results = result["variant_results"]

                    # Group labels by (target, beatmap_id) so each map is inserted once per DB.
                    by_target_bid = defaultdict(list)
                    for t_idx, beatmap_id, slot_label in refs:
                        by_target_bid[(t_idx, beatmap_id)].append(slot_label)

                    for (t_idx, beatmap_id), slot_labels in by_target_bid.items():
                        conn = conns[t_idx]
                        if not conn.in_transaction:
                            conn.execute("BEGIN")
                        conn.execute("SAVEPOINT beatmap")
                        try:
                            row_data = {**base_data, "beatmap_id": beatmap_id}
                            insert_base_beatmap(conn, row_data)
                            for mods, difficulty_result in variant_results.values():
                                variant_id, mods_string = insert_variant(
                                    conn, beatmap_id, mods, row_data, difficulty_result
                                )
                                for label in slot_labels:
                                    insert_tournament_prediction(conn, variant_id, mods_string, label)
                        except Exception as exc:
                            conn.execute("ROLLBACK TO beatmap")
                            conn.execute("RELEASE beatmap")
                            print(f"\nERROR inserting {beatmap_id} into {targets[t_idx].name}: {exc}")
                            stats[t_idx]["skipped"] += len(slot_labels)
                        else:
                            conn.execute("RELEASE beatmap")
                            stats[t_idx]["inserted"] += len(slot_labels)

                    if processed % BATCH_SIZE == 0:
                        for conn in conns:
                            conn.commit()
            finally:
                if executor is not None:
                    executor.shutdown(wait=True)

        view_sql = VIEW_MULTICATEGORY_SQL.read_text().strip().rstrip(";")
        clean_sql = CLEAN_MULTICATEGORY_SQL.read_text()

        print()
        print("=" * 66)
        print("Processing complete")
        print("=" * 66)
        for target, conn, s in zip(targets, conns, stats):
            conn.commit()
            s["multicategory"] = conn.execute(f"SELECT COUNT(*) FROM ({view_sql})").fetchone()[0]
            if not target.keep_multicategory:
                conn.executescript(clean_sql)
            map_count = conn.execute("SELECT COUNT(*) FROM beatmaps").fetchone()[0]
            print(
                f"{target.name:10s} ({target.db_path.name}): "
                f"files={s['files']:,}  inserted={s['inserted']:,}  skipped={s['skipped']:,}  "
                f"failed_variants={s['failed_variants']:,}  "
                f"multicategory={s['multicategory']:,} ({'kept' if target.keep_multicategory else 'removed'})  "
                f"final_beatmaps={map_count:,}"
            )
    finally:
        for conn in conns:
            conn.close()

    return stats


def default_targets(
    curated_db=CURATED_DB,
    curated_dir=CURATED_DIR,
    expanded_db=EXPANDED_DB,
    expanded_dir=EXPANDED_DIR,
    keep_curated_multicategory=False,
    keep_expanded_multicategory=True,
):
    return [
        CollectionTarget("curated", Path(curated_db).expanduser(), Path(curated_dir).expanduser(), keep_curated_multicategory),
        CollectionTarget("expanded", Path(expanded_db).expanduser(), Path(expanded_dir).expanduser(), keep_expanded_multicategory),
    ]


def main(
    database_path=None,
    root_dir=None,
    keep_multicategory=False,
    curated_db=CURATED_DB,
    curated_dir=CURATED_DIR,
    expanded_db=EXPANDED_DB,
    expanded_dir=EXPANDED_DIR,
    keep_curated_multicategory=False,
    keep_expanded_multicategory=True,
    num_workers=NUM_WORKERS,
):
    if database_path is not None or root_dir is not None:
        targets = [
            CollectionTarget(
                "custom",
                Path(database_path or EXPANDED_DB).expanduser(),
                Path(root_dir or EXPANDED_DIR).expanduser(),
                keep_multicategory,
            )
        ]
    else:
        targets = default_targets(
            curated_db=curated_db,
            curated_dir=curated_dir,
            expanded_db=expanded_db,
            expanded_dir=expanded_dir,
            keep_curated_multicategory=keep_curated_multicategory,
            keep_expanded_multicategory=keep_expanded_multicategory,
        )
    return populate_targets(targets, num_workers=num_workers)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument("--curated-db", type=Path, default=CURATED_DB, help=f"curated DB path (default {CURATED_DB.name})")
    parser.add_argument("--curated-dir", type=Path, default=CURATED_DIR, help="curated .osu folder (default data/curated)")
    parser.add_argument("--expanded-db", type=Path, default=EXPANDED_DB, help=f"expanded DB path (default {EXPANDED_DB.name})")
    parser.add_argument("--expanded-dir", type=Path, default=EXPANDED_DIR, help="expanded .osu folder (default data/expanded)")
    parser.add_argument(
        "--keep-curated-multicategory",
        action="store_true",
        help="keep multi-slot maps in curated_collection.db (by default they are removed)",
    )
    parser.add_argument(
        "--clean-expanded-multicategory",
        action="store_true",
        help="remove multi-slot maps from expanded_collection.db (by default they are kept)",
    )
    parser.add_argument("--db", type=Path, default=None, help="single-target override: database to create/extend")
    parser.add_argument("--data-dir", type=Path, default=None, help="single-target override: slot-named .osu folder")
    parser.add_argument(
        "--keep-multicategory",
        action="store_true",
        help="single-target override: keep multi-slot maps in --db",
    )
    parser.add_argument("--workers", type=int, default=NUM_WORKERS, help=f"worker processes (default {NUM_WORKERS})")
    args = parser.parse_args()

    main(
        database_path=args.db,
        root_dir=args.data_dir,
        keep_multicategory=args.keep_multicategory,
        curated_db=args.curated_db,
        curated_dir=args.curated_dir,
        expanded_db=args.expanded_db,
        expanded_dir=args.expanded_dir,
        keep_curated_multicategory=args.keep_curated_multicategory,
        keep_expanded_multicategory=not args.clean_expanded_multicategory,
        num_workers=args.workers,
    )
