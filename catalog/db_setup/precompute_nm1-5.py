"""
Store the NM1-NM5 probabilities of the XGBoost + SmallMLP classifier for each
NM variant in the recommender database (variant_predictions), and the outcome
of each attempt (classifier_prediction_status).

Extracts single-pass .osu features in parallel across CPU workers and runs
batched CPU inference via classifier/core/inference.py:classify_batch().
"""

import argparse
from concurrent.futures import ProcessPoolExecutor
import hashlib
import multiprocessing
import os
import sqlite3
import time
from pathlib import Path

import numpy as np
from tqdm import tqdm

from classifier.core import features
from classifier.core.inference import (
    Classifier,
    STAT_MODS,
    classify_batch,
    load_classifier,
)
NM_LABELS = ("NM1", "NM2", "NM3", "NM4", "NM5")

PROJECT_ROOT = Path(__file__).resolve().parents[2]
DB_PATH = PROJECT_ROOT / "catalog/dummy.db"
DATA_ROOT = PROJECT_ROOT / "catalog/data"

BATCH_SIZE = 2000
NUM_WORKERS = os.cpu_count() or 8

# The NM variants to classify:
#     "pending" -> only the variants with no status row yet
#     "failed"  -> pending + the variants whose last attempt failed
#     "all"     -> all the NM variants. This overwrites the existing
#                  predictions (use it after you train a new model).
SELECTION_MODE = "all"

VARIANT_FILTERS = {
    "pending": "s.variant_id IS NULL",
    "failed": "(s.variant_id IS NULL OR s.status = 'failed')",
    "all": "1 = 1",
}

def index_osu_files(root_dir):
    """Index local `.osu` files under `root_dir` by content MD5 checksum.

    Scans the same file tree as `populate.py` (including `*_1.osu` collision
    copies) so each catalog row can be matched to its `.osu` file by `md5`.

    Args:
        root_dir (str | Path): Root directory searched recursively for `.osu` files.

    Returns:
        dict[str, str]: Mapping `{md5_hex: file_path}` keeping the first sorted
            path per distinct MD5.

    Raises:
        OSError: If a discovered `.osu` file cannot be read.
    """
    index = {}
    paths = sorted(p for p in Path(root_dir).rglob("*") if p.suffix.lower() == ".osu")

    for i, path in enumerate(paths, start=1):
        index.setdefault(hashlib.md5(path.read_bytes(), usedforsecurity=False).hexdigest(), str(path))

        if i % 5000 == 0:
            print(f"Indexed {i:,}/{len(paths):,} files")

    print(f"Indexed {len(paths):,} .osu files ({len(index):,} distinct).")
    return index


# ============================================================
# Database
# ============================================================
def get_nm_variants(conn, mode):
    """Query NM variants to classify according to selection `mode`.

    Args:
        conn (sqlite3.Connection): Open catalog SQLite connection.
        mode (str): One of `"pending"`, `"failed"`, or `"all"` (see `VARIANT_FILTERS`).

    Returns:
        list[sqlite3.Row]: Ordered rows with columns `(variant_id, beatmap_id, md5)`.

    Raises:
        ValueError: If `mode` is not in `VARIANT_FILTERS`.
        sqlite3.OperationalError: If required catalog tables are missing.
    """
    if mode not in VARIANT_FILTERS:
        raise ValueError(f"Unknown selection mode {mode!r}; expected one of {list(VARIANT_FILTERS)}")

    return conn.execute(
        f"""
        SELECT v.variant_id, v.beatmap_id, b.md5
        FROM beatmap_variants v
        JOIN beatmaps b
            ON b.beatmap_id = v.beatmap_id
        LEFT JOIN classifier_prediction_status s
            ON s.variant_id = v.variant_id
        WHERE v.mods = 'NM'
          AND {VARIANT_FILTERS[mode]}
        ORDER BY v.variant_id
        """
    ).fetchall()


def load_all_stats_by_mod(conn, beatmap_ids):
    """Bulk-load variant stats for `beatmap_ids` across `STAT_MODS` in one scan.

    Args:
        conn (sqlite3.Connection): Open catalog SQLite connection.
        beatmap_ids (Iterable[str]): Beatmap IDs to retain.

    Returns:
        dict[str, dict[str, dict[str, float | int | None]]]: Nested mapping
            `{beatmap_id: {mod: {stat_name: value}}}`.

    Raises:
        sqlite3.OperationalError: If `beatmap_variants` is missing or malformed.
    """
    wanted = set(beatmap_ids)
    stat_cols = ", ".join(features.VARIANT_STATS)
    mod_placeholders = ", ".join("?" * len(STAT_MODS))
    stats = {}
    # Single scan filtered only by STAT_MODS avoids SQLite's max host-parameter limit on large beatmap_id IN clauses.
    cursor = conn.execute(
        f"""
        SELECT beatmap_id, mods, {stat_cols}
        FROM beatmap_variants
        WHERE mods IN ({mod_placeholders})
        """,
        tuple(STAT_MODS),
    )
    stat_names = features.VARIANT_STATS
    for row in cursor:
        bid = row[0]
        if bid not in wanted:
            continue
        stats.setdefault(bid, {})[row[1]] = dict(zip(stat_names, row[2:]))
    return stats


def save_predictions_batch(conn, prediction_rows, clear_variant_ids, status_rows):
    """Persist one batch of predictions, cleared prediction rows, and status rows.

    Args:
        conn (sqlite3.Connection): Open catalog SQLite connection.
        prediction_rows (Sequence[tuple]): Tuples `(variant_id, nm1, nm2, nm3, nm4, nm5)`.
        clear_variant_ids (Sequence[int]): Variant IDs whose NM1-NM5 columns should
            be reset to `NULL` after a failed or skipped re-run.
        status_rows (Sequence[tuple]): Tuples `(variant_id, status, error)`.

    Returns:
        None

    Raises:
        sqlite3.Error: If any batch statement fails.
    """
    if prediction_rows:
        conn.executemany(
            """
            INSERT INTO variant_predictions (variant_id, nm1, nm2, nm3, nm4, nm5)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(variant_id) DO UPDATE SET
                nm1 = excluded.nm1,
                nm2 = excluded.nm2,
                nm3 = excluded.nm3,
                nm4 = excluded.nm4,
                nm5 = excluded.nm5
            """,
            prediction_rows,
        )
    if clear_variant_ids:
        # Null out stale NM1-NM5 scores from earlier runs so newly skipped/failed maps never serve outdated predictions.
        conn.executemany(
            """
            UPDATE variant_predictions
            SET nm1 = NULL, nm2 = NULL, nm3 = NULL, nm4 = NULL, nm5 = NULL
            WHERE variant_id = ?
            """,
            [(vid,) for vid in clear_variant_ids],
        )
    if status_rows:
        conn.executemany(
            """
            INSERT INTO classifier_prediction_status (variant_id, status, error)
            VALUES (?, ?, ?)
            ON CONFLICT(variant_id) DO UPDATE SET
                status = excluded.status,
                error = excluded.error
            """,
            status_rows,
        )


def _extract_batch_features(chunk, files_by_md5, stats_by_beatmap, executor):
    """Resolve local files and extract combined variant + `.osu` feature vectors for one batch."""
    present_variants = []
    present_paths = []
    clear_ids = []
    status_rows = []
    skipped = 0
    failed = 0

    for v in chunk:
        file_path = files_by_md5.get(v["md5"])
        if file_path is None:
            failed += 1
            clear_ids.append(v["variant_id"])
            status_rows.append(
                (v["variant_id"], "failed", f"FileNotFoundError: Local .osu file not found for md5 {v['md5']}")
            )
        else:
            present_variants.append(v)
            present_paths.append(file_path)

    if executor is not None:
        extracted = list(executor.map(features.extract_osu_features_safe, present_paths, chunksize=32))
    else:
        extracted = [features.extract_osu_features_safe(p) for p in present_paths]

    ready_ids = []
    feature_rows = []
    for v, (outcome, payload) in zip(present_variants, extracted):
        vid = v["variant_id"]
        if outcome == "ok":
            var_vec = features.extract_variant_features(stats_by_beatmap.get(v["beatmap_id"]))
            feature_rows.append(np.concatenate([var_vec, payload]))
            ready_ids.append(vid)
        elif outcome == "skipped":
            skipped += 1
            clear_ids.append(vid)
            status_rows.append((vid, "skipped", payload))
        else:
            failed += 1
            clear_ids.append(vid)
            status_rows.append((vid, "failed", payload))

    return ready_ids, feature_rows, clear_ids, status_rows, skipped, failed


def _classify_feature_rows(classifier: Classifier, ready_ids, feature_rows, status_rows):
    """Run batched classifier inference and format prediction rows."""
    if not feature_rows:
        return [], 0
    x_batch = np.stack(feature_rows).astype(np.float32)
    preds = classify_batch(classifier, x_batch)
    prediction_rows = []
    for vid, pred in zip(ready_ids, preds):
        probs = pred["probabilities"]
        prediction_rows.append((vid, *(probs.get(label, 0.0) for label in NM_LABELS)))
        status_rows.append((vid, "success", None))
    return prediction_rows, len(prediction_rows)


def precompute(
    db_path=DB_PATH,
    data_root=DATA_ROOT,
    mode=SELECTION_MODE,
    batch_size=BATCH_SIZE,
    workers=NUM_WORKERS,
    classifier: Classifier | None = None,
):
    """Classify selected NM variants in parallel batches and persist probabilities and statuses.

    Args:
        db_path (str | Path): Catalog SQLite database path.
        data_root (str | Path): Root directory containing local `.osu` files.
        mode (str): Variant selection mode (`"pending"`, `"failed"`, or `"all"`).
        batch_size (int): Number of variants processed and committed per batch.
        workers (int): Worker process count for `.osu` feature extraction (`1` = in-process).
        classifier (Classifier | None): Preloaded classifier instance, or `None`
            to load from the default model directory.

    Returns:
        dict[str, int]: Outcome summary with keys `"successful"`, `"skipped"`,
            `"failed"`, and `"total"`.

    Raises:
        ValueError: If `mode` is invalid or saved model features mismatch.
        FileNotFoundError: If model artifacts are missing when `classifier` is `None`.
        sqlite3.Error: If database queries or commits fail.
    """
    t_start = time.perf_counter()
    print(f"Selection mode: {mode} | batch_size={batch_size:,} | workers={workers}")

    conn = sqlite3.connect(db_path)
    conn.row_factory = sqlite3.Row

    try:
        variants = get_nm_variants(conn, mode)
        total = len(variants)

        if total == 0:
            print("No NM variants require classifier prediction.")
            return {"successful": 0, "skipped": 0, "failed": 0, "total": 0}

        print("Indexing local .osu files...")
        files_by_md5 = index_osu_files(data_root)

        print(f"Bulk-loading NM/HD/HR/DT stats for {total:,} beatmaps...")
        stats_by_beatmap = load_all_stats_by_mod(conn, (v["beatmap_id"] for v in variants))

        if classifier is None:
            print("Loading classifier...")
            classifier = load_classifier()
        print(
            f"Loaded {len(classifier.models)} XGBoost + {len(classifier.mlp_models)} MLP fold models "
            f"({len(classifier.feature_names)} features, mlp_weight={classifier.mlp_weight:.2f})"
        )

        successful = skipped = failed = 0
        # Use forkserver rather than fork to avoid deadlocks after XGBoost/OpenMP threads and SQLite are initialized.
        mp_ctx = multiprocessing.get_context("forkserver") if "forkserver" in multiprocessing.get_all_start_methods() else None
        executor = ProcessPoolExecutor(max_workers=workers, mp_context=mp_ctx) if workers > 1 else None
        try:
            with tqdm(total=total, desc="Classifying NM variants") as pbar:
                for start in range(0, total, batch_size):
                    chunk = variants[start : start + batch_size]
                    ready_ids, feature_rows, clear_ids, status_rows, batch_skipped, batch_failed = (
                        _extract_batch_features(chunk, files_by_md5, stats_by_beatmap, executor)
                    )
                    skipped += batch_skipped
                    failed += batch_failed

                    prediction_rows, batch_successful = _classify_feature_rows(
                        classifier, ready_ids, feature_rows, status_rows
                    )
                    successful += batch_successful

                    save_predictions_batch(conn, prediction_rows, clear_ids, status_rows)
                    conn.commit()
                    pbar.update(len(chunk))
        finally:
            if executor is not None:
                executor.shutdown(wait=True)

        elapsed = time.perf_counter() - t_start
        print()
        print("=" * 60)
        print(f"Precomputation complete in {elapsed:.1f}s ({total / max(elapsed, 1e-3):.0f} maps/s)")
        print("=" * 60)
        print(f"Successful: {successful:,}")
        print(f"Skipped:    {skipped:,}")
        print(f"Failed:     {failed:,}")
        print(f"Total:      {total:,}")
        return {"successful": successful, "skipped": skipped, "failed": failed, "total": total}

    finally:
        conn.close()


def main():
    """Parse CLI arguments and run `precompute()` on the target catalog database.

    Returns:
        None

    Raises:
        ValueError: If `--mode` is invalid or model feature metadata mismatches.
        FileNotFoundError: If saved classifier artifacts are missing.
    """
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--db", type=Path, default=DB_PATH, help=f"recommender SQLite database (default {DB_PATH.name})")
    parser.add_argument("--data-root", type=Path, default=DATA_ROOT, help="root directory of local .osu files")
    parser.add_argument("--mode", choices=tuple(VARIANT_FILTERS), default=SELECTION_MODE, help="which NM variants to classify")
    parser.add_argument("--batch-size", type=int, default=BATCH_SIZE, help=f"maps per inference/commit batch (default {BATCH_SIZE})")
    parser.add_argument("--workers", type=int, default=NUM_WORKERS, help=f"feature-extraction workers (default {NUM_WORKERS})")
    args = parser.parse_args()
    precompute(
        db_path=args.db.expanduser(),
        data_root=args.data_root.expanduser(),
        mode=args.mode,
        batch_size=args.batch_size,
        workers=args.workers,
    )


if __name__ == "__main__":
    main()
