"""
Store the NM1-NM5 probabilities of the XGBoost + SmallMLP classifier for each
NM variant in the recommender database (variant_predictions), and the outcome
of each attempt (classifier_prediction_status).

Extracts single-pass .osu features in parallel across CPU workers and runs
batched CPU inference via classifier/inference.py:classify_batch().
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

from beatmap_classifier.classifier import features
from beatmap_classifier.classifier.inference import (
    STAT_MODS,
    classify_batch,
    load_classifier,
)
from beatmap_recommender.core.classifier_influence import NM_LABELS

PROJECT_ROOT = Path(__file__).resolve().parents[2]
DB_PATH = PROJECT_ROOT / "beatmap_recommender/recommender.vps.db"
DATA_ROOT = PROJECT_ROOT / "beatmap_recommender/data"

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
    """
    Return {MD5 of the file contents: path} for each .osu file under root_dir.
    These are the same files that populate.py scans (also the *_1.osu copies
    from the downloaders), so the code can find each inserted beatmap by its md5.
    """
    index = {}
    paths = sorted(p for p in Path(root_dir).rglob("*") if p.suffix.lower() == ".osu")

    for i, path in enumerate(paths, start=1):
        index.setdefault(hashlib.md5(path.read_bytes()).hexdigest(), str(path))

        if i % 5000 == 0:
            print(f"Indexed {i:,}/{len(paths):,} files")

    print(f"Indexed {len(paths):,} .osu files ({len(index):,} distinct).")
    return index


# ============================================================
# Database
# ============================================================
def get_nm_variants(conn, mode):
    """Return the NM variants to classify, filtered by `mode` (see SELECTION_MODE), with the md5 of their beatmap."""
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
    """Bulk-load {beatmap_id: {mod: {stat: value}}} for all STAT_MODS in one scan."""
    wanted = set(beatmap_ids)
    stat_cols = ", ".join(features.VARIANT_STATS)
    mod_placeholders = ", ".join("?" * len(STAT_MODS))
    stats = {}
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
    """Persist one batch of predictions, cleared rows, and status rows."""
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


def precompute(
    db_path=DB_PATH,
    data_root=DATA_ROOT,
    mode=SELECTION_MODE,
    batch_size=BATCH_SIZE,
    workers=NUM_WORKERS,
    classifier=None,
):
    """Classify the selected NM variants in parallel batches and store each result and status."""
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
        mp_ctx = multiprocessing.get_context("forkserver") if "forkserver" in multiprocessing.get_all_start_methods() else None
        executor = ProcessPoolExecutor(max_workers=workers, mp_context=mp_ctx) if workers > 1 else None
        try:
            with tqdm(total=total, desc="Classifying NM variants") as pbar:
                for start in range(0, total, batch_size):
                    chunk = variants[start : start + batch_size]

                    present_variants = []
                    present_paths = []
                    clear_ids = []
                    status_rows = []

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

                    if present_paths:
                        if executor is not None:
                            extracted = list(executor.map(features.extract_osu_features_safe, present_paths, chunksize=32))
                        else:
                            extracted = [features.extract_osu_features_safe(p) for p in present_paths]
                    else:
                        extracted = []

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

                    prediction_rows = []
                    if feature_rows:
                        X_batch = np.stack(feature_rows).astype(np.float32)
                        preds = classify_batch(classifier, X_batch)
                        for vid, pred in zip(ready_ids, preds):
                            probs = pred["probabilities"]
                            prediction_rows.append((vid, *(probs.get(label, 0.0) for label in NM_LABELS)))
                            status_rows.append((vid, "success", None))
                            successful += 1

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
