"""
Build classifier SQLite databases from slot-named .osu folders.

By default, populates BOTH databases in a single deduplicated pass:
  - classifier/curated_collection.db  <- data/curated/<SLOT>/   (cleans multi-slot maps)
  - classifier/expanded_collection.db <- data/expanded/<SLOT>/  (keeps multi-slot maps)

Identical .osu files (matched by MD5 across folders and across both collections)
are parsed and difficulty-calculated once, then inserted into every target
database that references them.

    python -m classifier.db_setup.populate

For a single custom database, pass --db and/or --data-dir (and optionally
--keep-multicategory).
"""

import argparse
from collections import defaultdict
from concurrent.futures import ProcessPoolExecutor
from contextlib import ExitStack, closing
from dataclasses import dataclass
import hashlib
import sqlite3
from pathlib import Path

from tqdm import tqdm

from classifier.core.features import STAT_MODS
from classifier.db_setup.db_insertion import (
    BEATMAP_COLUMNS,
    insert_base_beatmap,
    insert_tournament_prediction,
    insert_variant,
)
from classifier.db_setup.db_table_creation import create_tables
from catalog.db_setup.beatmap_mods import calculate_difficulty
from catalog.db_setup.parser import parse_osu_file
from catalog.db_setup.star_calculator import VersionAwareOsuCalculator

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
MOD_VARIANTS = {m: ([] if m == "NM" else [m]) for m in STAT_MODS}

_worker_calculator = None


@dataclass(frozen=True)
class CollectionTarget:
    """Configuration for one classifier SQLite database target.

    Attributes:
        name (str): Human-readable target label (e.g. `"curated"`, `"expanded"`).
        db_path (Path): Destination SQLite database file path.
        data_dir (Path): Root folder containing slot-named subdirectories of `.osu` files.
        keep_multicategory (bool): Whether to retain beatmaps appearing in multiple
            slots (`True` for multi-label expanded training; `False` for curated
            single-slot evaluation).
    """

    name: str
    db_path: Path
    data_dir: Path
    keep_multicategory: bool


def init_worker():
    """Initialize a process-local `VersionAwareOsuCalculator` in each pool worker.

    Returns:
        None
    """
    global _worker_calculator
    _worker_calculator = VersionAwareOsuCalculator()


def process_beatmap(file_path):
    """Parse one `.osu` file and compute difficulty across all `MOD_VARIANTS`.

    Intended to execute inside worker processes without touching SQLite.

    Args:
        file_path (str | Path): Path to the `.osu` file.

    Returns:
        dict: Result payload with `"success"` (`bool`) and `"file_path"` (`str | Path`).
            On success, includes `"base_data"` (`dict`) and `"variant_results"`
            (`dict[str, tuple[list[str], CalculationResult]]`). On failure,
            includes `"reason"` (`str`).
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
    # Tune SQLite for offline bulk ingestion; negative cache_size (-200000) sets ~200 MiB in KiB.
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
    hash_to_path = {}
    representative_paths = []
    refs_by_path = defaultdict(list)
    file_counts = [0] * len(targets)

    for t_idx, target in enumerate(targets):
        root_dir = Path(target.data_dir)
        if not root_dir.exists():
            print(f"[{target.name}] WARNING: directory does not exist: {root_dir}")
            continue

        osu_files = sorted(
            (p for p in root_dir.rglob("*") if p.is_file() and p.suffix.lower() == ".osu"),
            key=str,
        )
        file_counts[t_idx] = len(osu_files)
        for path in osu_files:
            digest = hashlib.sha256(path.read_bytes()).hexdigest()
            rep = hash_to_path.get(digest)
            if rep is None:
                rep = hash_to_path[digest] = str(path)
                representative_paths.append(rep)
            # downloader_backoff.py saves each map as <beatmap_id>.osu. Use that
            # stem instead of BeatmapID in the file (which can be missing or 0).
            refs_by_path[rep].append((t_idx, path.stem, path.parent.name))

    return representative_paths, refs_by_path, file_counts


def _iter_beatmap_results(stack, unique_paths, num_workers):
    """Yield `process_beatmap` results either in-process or via a worker pool."""
    if num_workers == 1:
        init_worker()
        return map(process_beatmap, unique_paths)
    print(f"Starting {num_workers} difficulty workers...")
    executor = stack.enter_context(ProcessPoolExecutor(max_workers=num_workers, initializer=init_worker))
    # chunksize=1 avoids load imbalance when marathon beatmaps cluster in one chunk.
    return executor.map(process_beatmap, unique_paths, chunksize=1)


def _insert_map_into_target(conn, target_name, beatmap_id, base_data, variant_results, slot_labels, target_stats):
    """Insert one beatmap, its variants, and slot labels into `conn` inside a `SAVEPOINT`."""
    if not conn.in_transaction:
        conn.execute("BEGIN")
    # Isolate each map in a SAVEPOINT so one insertion error never rolls back the whole batch.
    conn.execute("SAVEPOINT beatmap")
    try:
        row_data = {**base_data, "beatmap_id": beatmap_id}
        insert_base_beatmap(conn, row_data)
        for mods, difficulty_result in variant_results.values():
            variant_id, mods_string = insert_variant(conn, beatmap_id, mods, row_data, difficulty_result)
            for label in slot_labels:
                insert_tournament_prediction(conn, variant_id, mods_string, label)
    except Exception as exc:
        conn.execute("ROLLBACK TO beatmap")
        conn.execute("RELEASE beatmap")
        print(f"\nERROR inserting {beatmap_id} into {target_name}: {exc}")
        target_stats["skipped"] += len(slot_labels)
    else:
        conn.execute("RELEASE beatmap")
        target_stats["inserted"] += len(slot_labels)


def _record_worker_result(result, refs, targets, conns, stats):
    """Apply a single worker result across all target databases that reference it."""
    if not result["success"]:
        is_diff_fail = result.get("reason") == "difficulty failed"
        for t_idx, _, _ in refs:
            stats[t_idx]["skipped"] += 1
            if is_diff_fail:
                stats[t_idx]["failed_variants"] += 1
        return

    # Group labels by (target, beatmap_id) so each map is inserted once per DB.
    by_target_bid = defaultdict(list)
    for t_idx, beatmap_id, slot_label in refs:
        by_target_bid[(t_idx, beatmap_id)].append(slot_label)

    for (t_idx, beatmap_id), slot_labels in by_target_bid.items():
        _insert_map_into_target(
            conns[t_idx],
            targets[t_idx].name,
            beatmap_id,
            result["base_data"],
            result["variant_results"],
            slot_labels,
            stats[t_idx],
        )


def _finalize_targets(targets, conns, stats):
    """Commit all target DBs, optionally clean multicategory maps, and print summaries."""
    view_sql = VIEW_MULTICATEGORY_SQL.read_text().strip().rstrip(";")
    clean_sql = CLEAN_MULTICATEGORY_SQL.read_text()

    print("\n" + "=" * 66 + "\nProcessing complete\n" + "=" * 66)
    for target, conn, s in zip(targets, conns, stats):
        conn.commit()
        s["multicategory"] = conn.execute(f"SELECT COUNT(*) FROM ({view_sql})").fetchone()[0]
        # Curated DB strips multi-slot maps for clean single-slot baselines; expanded DB keeps multi-label rows.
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


def populate_targets(targets, num_workers=NUM_WORKERS):
    """Populate all `CollectionTarget` databases in one MD5-deduplicated pass.

    Identical `.osu` files across slot folders and across targets are parsed
    and difficulty-calculated once, then inserted into every referencing DB.

    Args:
        targets (Sequence[CollectionTarget]): Target databases and input folders.
        num_workers (int): Worker process count (`1` runs in-process).

    Returns:
        list[dict[str, int]]: Per-target summary counters with keys `"files"`,
            `"inserted"`, `"skipped"`, `"failed_variants"`, and `"multicategory"`.

    Raises:
        OSError: If required SQL scripts (`view_multicategory_maps.sql`,
            `clean_multicategory_maps.sql`) cannot be read.
        sqlite3.Error: If database initialization or final commit/cleanup fails.
    """
    stats = [
        {"files": 0, "inserted": 0, "skipped": 0, "failed_variants": 0, "multicategory": 0}
        for _ in targets
    ]

    with ExitStack() as stack:
        conns = [stack.enter_context(closing(_open_target_db(t.db_path))) for t in targets]
        print("Scanning and deduplicating .osu files across targets...")
        unique_paths, refs_by_path, file_counts = _scan_targets(targets)
        for t, s, cnt in zip(targets, stats, file_counts):
            s["files"] = cnt
            print(f"  {t.name:10s}: {cnt:6,d} files -> {t.db_path} (multicategory={'keep' if t.keep_multicategory else 'remove'})")
        print(f"Total files: {int(sum(file_counts)):,} -> {len(unique_paths):,} unique .osu files to compute.")

        if unique_paths:
            results_iter = _iter_beatmap_results(stack, unique_paths, num_workers)
            for processed, result in enumerate(
                tqdm(results_iter, total=len(unique_paths), desc="Processing unique beatmaps"),
                start=1,
            ):
                _record_worker_result(result, refs_by_path[result["file_path"]], targets, conns, stats)
                if processed % BATCH_SIZE == 0:
                    for conn in conns:
                        conn.commit()

        _finalize_targets(targets, conns, stats)

    return stats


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
    """Build either a custom single classifier DB or both curated and expanded DBs.

    Args:
        database_path (str | Path | None): Single-target DB override.
        root_dir (str | Path | None): Single-target `.osu` directory override.
        keep_multicategory (bool): Multi-slot retention policy for single-target mode.
        curated_db (str | Path): Curated SQLite DB path in dual-target mode.
        curated_dir (str | Path): Curated `.osu` directory in dual-target mode.
        expanded_db (str | Path): Expanded SQLite DB path in dual-target mode.
        expanded_dir (str | Path): Expanded `.osu` directory in dual-target mode.
        keep_curated_multicategory (bool): Keep multi-slot maps in `curated_db`.
        keep_expanded_multicategory (bool): Keep multi-slot maps in `expanded_db`.
        num_workers (int): Worker process count for difficulty calculation.

    Returns:
        list[dict[str, int]]: Per-target stats returned by `populate_targets()`.
    """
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
        targets = [
            CollectionTarget("curated", Path(curated_db).expanduser(), Path(curated_dir).expanduser(), keep_curated_multicategory),
            CollectionTarget("expanded", Path(expanded_db).expanduser(), Path(expanded_dir).expanduser(), keep_expanded_multicategory),
        ]
    return populate_targets(targets, num_workers=num_workers)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--curated-db", type=Path, default=CURATED_DB, help=f"curated DB path (default {CURATED_DB.name})")
    parser.add_argument("--curated-dir", type=Path, default=CURATED_DIR, help="curated .osu folder (default data/curated)")
    parser.add_argument("--expanded-db", type=Path, default=EXPANDED_DB, help=f"expanded DB path (default {EXPANDED_DB.name})")
    parser.add_argument("--expanded-dir", type=Path, default=EXPANDED_DIR, help="expanded .osu folder (default data/expanded)")
    parser.add_argument("--keep-curated-multicategory", action="store_true", help="keep multi-slot maps in curated_collection.db")
    parser.add_argument("--clean-expanded-multicategory", action="store_true", help="remove multi-slot maps from expanded_collection.db")
    parser.add_argument("--db", dest="database_path", type=Path, default=None, help="single-target override: database to create/extend")
    parser.add_argument("--data-dir", dest="root_dir", type=Path, default=None, help="single-target override: slot-named .osu folder")
    parser.add_argument("--keep-multicategory", action="store_true", help="single-target override: keep multi-slot maps in --db")
    parser.add_argument("--workers", dest="num_workers", type=int, default=NUM_WORKERS, help=f"worker processes (default {NUM_WORKERS})")
    opts = vars(parser.parse_args())
    opts["keep_expanded_multicategory"] = not opts.pop("clean_expanded_multicategory")
    main(**opts)
