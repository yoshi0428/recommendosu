"""
Train the single-pass 50/50 XGBoost + SmallMLP classifier (classifier/features.py
+ classifier/model.py) that inference.py and precompute_nm1-5.py use.

    python -m beatmap_classifier.train_classifier

By default, it reads beatmap_classifier/expanded_collection.db and the .osu
files in beatmap_classifier/data/expanded/<SLOT>/, and appends any additional
NM1-NM5 maps present only in beatmap_classifier/curated_collection.db (reading
their .osu files from beatmap_classifier/data/curated/<SLOT>/).
populate.py builds both databases together in one pass:

    python -m beatmap_classifier.classifier_db_setup.populate

--db and --osu-dir select a different database and its .osu files (searched
recursively, named <beatmap_id>.osu). Pass --no-extra-db to train on --db alone.

Each fold (5 folds, grouped by beatmapset) trains one joint multi-output
XGBoost model and one small 2-layer tabular MLP (exported to pure-NumPy .npz
weights so inference has no PyTorch dependency). Out-of-fold predictions and
models are saved to --out.
"""

import argparse
from concurrent.futures import ProcessPoolExecutor
import sqlite3
import time
from pathlib import Path

import numpy as np
from sklearn.metrics import average_precision_score, roc_auc_score
from sklearn.model_selection import GroupKFold

from beatmap_classifier.classifier import features, model as clf_model
from beatmap_classifier.classifier.training_data import get_tournament_label_sets

CLASSIFIER_DIR = Path(__file__).resolve().parent
DEFAULT_DB = CLASSIFIER_DIR / "expanded_collection.db"
DEFAULT_OSU_DIR = CLASSIFIER_DIR / "data/expanded"
DEFAULT_EXTRA_DB = CLASSIFIER_DIR / "curated_collection.db"
DEFAULT_EXTRA_OSU_DIR = CLASSIFIER_DIR / "data/curated"
DEFAULT_OUT = CLASSIFIER_DIR / "models/classifier"
CLASSES = ["nm1", "nm2", "nm3", "nm4", "nm5"]
FOLDS = 5


def variant_stats(db_path, beatmap_ids):
    """Return {beatmap_id: {mod: {stat: value}}} for features.STAT_MODS."""
    conn = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
    conn.row_factory = sqlite3.Row
    wanted = set(map(str, beatmap_ids))
    stats = {}
    for row in conn.execute("SELECT * FROM beatmap_variants"):
        bid = str(row["beatmap_id"])
        if row["mods"] in features.STAT_MODS and bid in wanted:
            stats.setdefault(bid, {})[row["mods"]] = dict(row)
    conn.close()
    return stats


def _extract_worker(task):
    bid, path_str = task
    osu_feats = features.extract_osu_features(path_str)
    if osu_feats is None:
        return bid, None, None
    return bid, features.beatmapset_id(path_str), osu_feats


def load_dataset(db_path, osu_dir, classes=CLASSES, workers=None, extra_db=None, extra_osu_dir=None):
    """
    Return (feature matrix X, multi-hot labels Y, beatmapset groups, beatmap IDs)
    for maps with at least one slot in classes and a readable .osu file.

    When extra_db is provided and exists, maps present only in extra_db (not
    already in db_path) are appended with normal weight 1 using their stats from
    extra_db and fallback .osu lookup in extra_osu_dir.
    """
    with sqlite3.connect(f"file:{db_path}?mode=ro", uri=True) as conn:
        label_sets = get_tournament_label_sets(conn.cursor())

    files = {p.stem: str(p) for p in Path(osu_dir).expanduser().rglob("*.osu")}
    if extra_osu_dir is not None and Path(extra_osu_dir).expanduser().exists():
        for p in Path(extra_osu_dir).expanduser().rglob("*.osu"):
            files.setdefault(p.stem, str(p))

    skipped = {"no slot in classes": 0, "no .osu file": 0, "unparseable": 0}
    candidates = []  # (bid, path_str, y, is_extra)
    primary_ids = set()

    for bid in sorted(label_sets):
        y = [c for c in classes if c in label_sets[bid]]
        if not y:
            skipped["no slot in classes"] += 1
            continue
        path_str = files.get(bid)
        if path_str is None:
            skipped["no .osu file"] += 1
            continue
        candidates.append((bid, path_str, y, False))
        primary_ids.add(bid)

    extra_ids = []
    use_extra = (
        extra_db is not None
        and Path(extra_db).expanduser().exists()
        and Path(extra_db).expanduser().resolve() != Path(db_path).expanduser().resolve()
    )
    if use_extra:
        with sqlite3.connect(f"file:{extra_db}?mode=ro", uri=True) as conn:
            extra_label_sets = get_tournament_label_sets(conn.cursor())
        for bid in sorted(extra_label_sets):
            if bid in primary_ids:
                continue
            y = [c for c in classes if c in extra_label_sets[bid]]
            if not y:
                continue
            path_str = files.get(bid)
            if path_str is None:
                skipped["no .osu file"] += 1
                continue
            candidates.append((bid, path_str, y, True))
            extra_ids.append(bid)

    candidates.sort(key=lambda item: item[0])
    stats = variant_stats(db_path, primary_ids)
    if extra_ids:
        stats.update(variant_stats(extra_db, extra_ids))

    tasks = [(bid, path_str) for bid, path_str, _, _ in candidates]
    label_by_id = {bid: y for bid, _, y, _ in candidates}
    extra_id_set = set(extra_ids)

    t0 = time.time()
    X_rows, labels, groups, ids = [], [], [], []
    n_extra_kept = 0
    if workers == 1:
        extracted = map(_extract_worker, tasks)
    else:
        with ProcessPoolExecutor(max_workers=workers) as executor:
            extracted = list(executor.map(_extract_worker, tasks, chunksize=64))

    for bid, group, osu_feats in extracted:
        if osu_feats is None:
            skipped["unparseable"] += 1
            continue
        var_feats = features.extract_variant_features(stats.get(bid, {}))
        X_rows.append(np.concatenate([var_feats, osu_feats]))
        labels.append(label_by_id[bid])
        groups.append(group)
        ids.append(bid)
        if bid in extra_id_set:
            n_extra_kept += 1

    X = np.stack(X_rows).astype(np.float32) if X_rows else np.zeros((0, len(features.FEATURE_NAMES)), np.float32)
    Y = np.zeros((len(ids), len(classes)), np.float32)
    for i, y in enumerate(labels):
        Y[i, [classes.index(c) for c in y]] = 1.0

    extra_msg = f" ({len(ids) - n_extra_kept:,} primary + {n_extra_kept:,} extra)" if n_extra_kept else ""
    print(f"{len(ids):,} maps{extra_msg} from {len(set(groups)):,} mapsets in {time.time() - t0:.1f}s; skipped {skipped}")
    print(
        f"features: {X.shape[1]}; maps per slot: {dict(zip(classes, Y.sum(0).astype(int).tolist()))}; "
        f"in several slots: {(Y.sum(1) > 1).mean():.1%}"
    )
    return X, Y, np.array(groups), ids


def _bce(Y, P):
    eps = 1e-7
    pc = np.clip(P, eps, 1 - eps)
    return float(-(Y * np.log(pc) + (1 - Y) * np.log(1 - pc)).mean())


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--db", type=Path, default=DEFAULT_DB, help="classifier database (default expanded_collection.db)")
    parser.add_argument("--osu-dir", type=Path, default=DEFAULT_OSU_DIR, help="its .osu files (default data/expanded)")
    parser.add_argument("--extra-db", type=Path, default=DEFAULT_EXTRA_DB,
                        help="optional extra DB for maps missing from --db (default curated_collection.db)")
    parser.add_argument("--extra-osu-dir", type=Path, default=DEFAULT_EXTRA_OSU_DIR,
                        help="fallback .osu directory for --extra-db (default data/curated)")
    parser.add_argument("--no-extra-db", action="store_true", help="disable appending maps from --extra-db")
    parser.add_argument("--out", type=Path, default=DEFAULT_OUT, help="output model directory (default models/classifier)")
    parser.add_argument("--device", default=None, choices=("cpu", "cuda"), help="training device (default auto)")
    parser.add_argument("--mlp-weight", type=float, default=clf_model.DEFAULT_MLP_WEIGHT,
                        help="SmallMLP blend weight in [0, 1] (0 disables MLP, default 0.5)")
    parser.add_argument("--workers", type=int, default=None, help="worker processes for .osu feature extraction")
    args = parser.parse_args()

    extra_db = None if args.no_extra_db else args.extra_db
    extra_osu_dir = None if args.no_extra_db else args.extra_osu_dir

    device = clf_model.resolve_device(args.device)
    use_mlp = args.mlp_weight > 0.0
    print(f"Training device: {device} | MLP blend weight: {args.mlp_weight:.2f}")

    X, Y, groups, ids = load_dataset(
        args.db, args.osu_dir, workers=args.workers, extra_db=extra_db, extra_osu_dir=extra_osu_dir
    )

    xgb_models, mlp_models = [], []
    oof_xgb, oof_mlp, oof = np.zeros_like(Y), np.zeros_like(Y), np.zeros_like(Y)

    for k, (train_rows, val_rows) in enumerate(GroupKFold(n_splits=FOLDS).split(ids, groups=groups)):
        t0 = time.time()
        m_xgb = clf_model.train_fold(
            X[train_rows], Y[train_rows], X[val_rows], Y[val_rows], device=device, random_state=k
        )
        p_xgb = clf_model.predict([m_xgb], X[val_rows])
        oof_xgb[val_rows] = p_xgb
        xgb_models.append(m_xgb)

        if use_mlp:
            m_mlp = clf_model.train_mlp_fold(
                X[train_rows], Y[train_rows], X[val_rows], Y[val_rows], device=device, random_state=100 * k
            )
            p_mlp = m_mlp.predict_proba(X[val_rows])
            oof_mlp[val_rows] = p_mlp
            mlp_models.append(m_mlp)
            preds = (1.0 - args.mlp_weight) * p_xgb + args.mlp_weight * p_mlp
            extra = f"  xgb_bce={_bce(Y[val_rows], p_xgb):.4f}  mlp_bce={_bce(Y[val_rows], p_mlp):.4f}"
        else:
            preds = p_xgb
            extra = ""

        oof[val_rows] = preds
        val_bce = _bce(Y[val_rows], preds)
        val_top1 = float((Y[val_rows][np.arange(len(val_rows)), preds.argmax(1)] > 0).mean())
        print(
            f"fold {k + 1}/{FOLDS}  trees={m_xgb.best_iteration + 1:4d}  val_bce={val_bce:.4f}  "
            f"val_top1={val_top1:.4f}{extra}  ({time.time() - t0:.1f}s)",
            flush=True,
        )

    oof_bce = _bce(Y, oof)
    oof_brier = float(((Y - oof) ** 2).mean())
    hit = Y[np.arange(len(Y)), oof.argmax(1)] > 0
    single = Y.sum(1) == 1
    single_acc = float((oof[single].argmax(1) == Y[single].argmax(1)).mean())
    macro_ap = float(average_precision_score(Y, oof, average="macro"))
    macro_auc = float(roc_auc_score(Y, oof, average="macro"))

    if use_mlp:
        print(
            f"\ncomponent OOF BCE: XGB={_bce(Y, oof_xgb):.4f} | SmallMLP={_bce(Y, oof_mlp):.4f} | "
            f"Blend={oof_bce:.4f}"
        )
    print(
        f"out-of-fold BCE: {oof_bce:.4f} | Brier: {oof_brier:.4f} | "
        f"top-1: {hit.mean():.4f} | single-slot: {single_acc:.4f} | "
        f"macro AP: {macro_ap:.4f} | macro AUC: {macro_auc:.4f}"
    )
    for j, c in enumerate(CLASSES):
        rows = Y[:, j] > 0
        ap = float(average_precision_score(Y[:, j], oof[:, j]))
        auc = float(roc_auc_score(Y[:, j], oof[:, j]))
        print(f"  {c.upper():5s} {rows.sum():6,d} maps  top-1 {hit[rows].mean():.4f}  AP {ap:.4f}  AUC {auc:.4f}")

    clf_model.save(
        args.out,
        xgb_models,
        [c.upper() for c in CLASSES],
        features.FEATURE_NAMES,
        mlp_models=mlp_models,
        mlp_weight=args.mlp_weight,
        info={
            "db": str(args.db),
            **({"extra_db": str(extra_db)} if extra_db and extra_db.exists() else {}),
            "maps": len(ids),
            "oof_bce": oof_bce,
            "oof_brier": oof_brier,
            "oof_top1": float(hit.mean()),
            "oof_single_slot_accuracy": single_acc,
            "oof_macro_ap": macro_ap,
            "oof_macro_auc": macro_auc,
            **({"oof_xgb_bce": _bce(Y, oof_xgb), "oof_mlp_bce": _bce(Y, oof_mlp)} if use_mlp else {}),
        },
    )
    np.savez(args.out / "oof_predictions.npz", beatmap_ids=np.array(ids), Y=Y, oof=oof)
    print(f"saved {len(xgb_models)} XGBoost + {len(mlp_models)} NumpyMLP fold models to {args.out}")


if __name__ == "__main__":
    main()
