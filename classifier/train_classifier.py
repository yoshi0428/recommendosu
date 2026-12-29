"""Train the single-pass 50/50 XGBoost + SmallMLP classifier directly from slot `.osu` folders.

    python -m classifier.train_classifier

Scans `classifier/data/expanded/<SLOT>/*.osu` (keeping multi-slot labels) and
optionally appends additional maps from `classifier/data/curated/<SLOT>/*.osu`
(dropping multi-slot maps by default). Each worker computes NM/HD/HR/DT stats
via `rosu-pp-py` (`lazer=True`) alongside `.osu` geometry/rhythm features in a
single pass, with no intermediate SQLite database.
"""

import argparse
from concurrent.futures import ProcessPoolExecutor
import time
from pathlib import Path

import numpy as np
from sklearn.metrics import average_precision_score, roc_auc_score
from sklearn.model_selection import GroupKFold

from catalog.db_setup.beatmap_mods import build_variant_stats, calculate_variants_rosu
from catalog.db_setup.parser import decode_osu_bytes, parse_osu_bytes
from classifier.core import features, model as clf_model
from classifier.core.training_data import scan_slot_directory

CLASSIFIER_DIR = Path(__file__).resolve().parent
DEFAULT_OSU_DIR = CLASSIFIER_DIR / "data/expanded"
DEFAULT_EXTRA_OSU_DIR = CLASSIFIER_DIR / "data/curated"
DEFAULT_OUT = CLASSIFIER_DIR / "models/classifier"
CLASSES = ["nm1", "nm2", "nm3", "nm4", "nm5"]
FOLDS = 5
CLASSIFIER_MOD_VARIANTS = {m: ([] if m == "NM" else [m]) for m in features.STAT_MODS}


def _extract_worker(task):
    """Extract combined variant (`rosu-pp-py`) + `.osu` features in one worker pass."""
    bid, path_str = task
    try:
        raw_bytes = Path(path_str).read_bytes()
        text = decode_osu_bytes(raw_bytes)
        osu_feats = features.extract_osu_features_from_text(text)
        bm_data = parse_osu_bytes(raw_bytes) if osu_feats is not None else None
    except Exception:
        return bid, None, None

    if osu_feats is None or bm_data is None:
        return bid, None, None
    if bm_data["ar"] is None:
        bm_data["ar"] = bm_data["od"]

    try:
        calc = calculate_variants_rosu(raw_bytes, CLASSIFIER_MOD_VARIANTS, lazer=True)
    except Exception:
        return bid, None, None
    if not calc.get("ok"):
        return bid, None, None

    stats_by_mod = {
        mod: build_variant_stats(bm_data, calc["variant_results"][mod][1], calc["variant_results"][mod][0])
        for mod in features.STAT_MODS
    }
    var_feats = features.extract_variant_features(stats_by_mod)
    group = features.beatmapset_id_from_text(text, Path(path_str).stem)
    return bid, group, np.concatenate([var_feats, osu_feats])


def _collect_folder_candidates(osu_dir, *, is_extra, keep_multicategory, classes, seen_ids, skipped):
    """Collect labeled `(beatmap_id, path, slots)` tuples from one slot folder tree."""
    label_sets, paths = scan_slot_directory(osu_dir, keep_multicategory=keep_multicategory)
    candidates = []
    for bid in sorted(label_sets):
        if bid in seen_ids:
            continue
        y = [c for c in classes if c in label_sets[bid]]
        if not y:
            if not is_extra:
                skipped["no slot in classes"] += 1
            continue
        candidates.append((bid, paths[bid], y))
        seen_ids.add(bid)
    return candidates


def _extract_feature_rows(candidates, extra_id_set, workers, skipped):
    """Run `_extract_worker` over all candidates and assemble feature/label lists."""
    tasks = [(bid, path_str) for bid, path_str, _ in candidates]
    label_by_id = {bid: y for bid, _, y in candidates}

    if workers == 1:
        extracted = list(map(_extract_worker, tasks))
    else:
        with ProcessPoolExecutor(max_workers=workers) as executor:
            extracted = list(executor.map(_extract_worker, tasks, chunksize=32))

    x_rows, labels, groups, ids = [], [], [], []
    n_extra_kept = 0
    for bid, group, feat_vec in extracted:
        if feat_vec is None:
            skipped["unparseable"] += 1
            continue
        x_rows.append(feat_vec)
        labels.append(label_by_id[bid])
        groups.append(group)
        ids.append(bid)
        if bid in extra_id_set:
            n_extra_kept += 1
    return x_rows, labels, groups, ids, n_extra_kept


def load_dataset(
    osu_dir,
    classes=None,
    workers=None,
    extra_osu_dir=None,
    *,
    keep_multicategory=True,
    keep_extra_multicategory=False,
):
    """Build `(X, Y, groups, ids)` directly from slot `.osu` folders."""
    if classes is None:
        classes = CLASSES

    primary_root = Path(osu_dir).expanduser()
    if not primary_root.exists():
        raise FileNotFoundError(f"Primary .osu directory not found: {primary_root}")
    sources = [(primary_root, False, keep_multicategory)]
    if extra_osu_dir is not None:
        extra_root = Path(extra_osu_dir).expanduser()
        if extra_root.exists() and extra_root.resolve() != primary_root.resolve():
            sources.append((extra_root, True, keep_extra_multicategory))

    skipped = {"no slot in classes": 0, "unparseable": 0}
    candidates, seen_ids, extra_id_set = [], set(), set()
    for src_dir, is_extra, keep_multi in sources:
        src_candidates = _collect_folder_candidates(
            src_dir,
            is_extra=is_extra,
            keep_multicategory=keep_multi,
            classes=classes,
            seen_ids=seen_ids,
            skipped=skipped,
        )
        candidates.extend(src_candidates)
        if is_extra:
            extra_id_set.update(bid for bid, _, _ in src_candidates)

    candidates.sort(key=lambda item: item[0])

    t0 = time.time()
    x_rows, labels, groups, ids, n_extra_kept = _extract_feature_rows(
        candidates, extra_id_set, workers, skipped
    )

    X = np.stack(x_rows).astype(np.float32) if x_rows else np.zeros((0, len(features.FEATURE_NAMES)), np.float32)
    Y = np.zeros((len(ids), len(classes)), np.float32)
    for i, y in enumerate(labels):
        Y[i, [classes.index(c) for c in y]] = 1.0

    extra_msg = f" ({len(ids) - n_extra_kept:,} primary + {n_extra_kept:,} extra)" if n_extra_kept else ""
    print(f"{len(ids):,} maps{extra_msg} from {len(set(groups)):,} mapsets in {time.time() - t0:.1f}s; skipped {skipped}")
    multi_frac = float((Y.sum(1) > 1).mean()) if len(Y) else 0.0
    print(
        f"features: {X.shape[1]}; maps per slot: {dict(zip(classes, Y.sum(0).astype(int).tolist()))}; "
        f"in several slots: {multi_frac:.1%}"
    )
    return X, Y, np.array(groups), ids


def _bce(y_true, y_pred):
    eps = 1e-7
    pc = np.clip(y_pred, eps, 1 - eps)
    return float(-(y_true * np.log(pc) + (1 - y_true) * np.log(1 - pc)).mean())


def _run_cv_folds(X, Y, groups, ids, *, device, mlp_weight):
    """Train `FOLDS` GroupKFold XGBoost (+ optional SmallMLP) models and collect OOF predictions."""
    use_mlp = mlp_weight > 0.0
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
            preds = (1.0 - mlp_weight) * p_xgb + mlp_weight * p_mlp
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

    return xgb_models, mlp_models, oof_xgb, oof_mlp, oof


def _report_and_save(args, extra_osu_dir, ids, Y, xgb_models, mlp_models, oof_xgb, oof_mlp, oof):
    """Log OOF metrics and write fold models, config, and `oof_predictions.npz`."""
    use_mlp = args.mlp_weight > 0.0
    oof_bce = _bce(Y, oof)
    oof_brier = float(((Y - oof) ** 2).mean())
    hit = Y[np.arange(len(Y)), oof.argmax(1)] > 0
    single = Y.sum(1) == 1
    single_acc = float((oof[single].argmax(1) == Y[single].argmax(1)).mean()) if single.any() else 0.0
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

    extra_path = extra_osu_dir.expanduser() if extra_osu_dir is not None else None
    include_extra = (
        extra_path is not None
        and extra_path.exists()
        and extra_path.resolve() != args.osu_dir.expanduser().resolve()
    )
    clf_model.save(
        args.out,
        xgb_models,
        [c.upper() for c in CLASSES],
        features.FEATURE_NAMES,
        mlp_models=mlp_models,
        mlp_weight=args.mlp_weight,
        info={
            "osu_dir": str(args.osu_dir),
            **({"extra_osu_dir": str(extra_path)} if include_extra else {}),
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


def main():
    """Parse CLI arguments, train 5-fold GroupKFold XGBoost + SmallMLP models, and save artifacts."""
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--osu-dir", type=Path, default=DEFAULT_OSU_DIR, help="primary slot .osu folder (default data/expanded)")
    parser.add_argument("--extra-osu-dir", type=Path, default=DEFAULT_EXTRA_OSU_DIR,
                        help="optional extra slot .osu folder for maps missing from --osu-dir (default data/curated)")
    parser.add_argument("--no-extra-osu-dir", action="store_true", help="disable appending maps from --extra-osu-dir")
    parser.add_argument("--clean-primary-multicategory", action="store_true", help="drop multi-slot maps in --osu-dir")
    parser.add_argument("--keep-extra-multicategory", action="store_true", help="keep multi-slot maps in --extra-osu-dir")
    parser.add_argument("--out", type=Path, default=DEFAULT_OUT, help="output model directory (default models/classifier)")
    parser.add_argument("--device", default=None, choices=("cpu", "cuda"), help="training device (default auto)")
    parser.add_argument("--mlp-weight", type=float, default=clf_model.DEFAULT_MLP_WEIGHT,
                        help="SmallMLP blend weight in [0, 1] (0 disables MLP, default 0.5)")
    parser.add_argument("--workers", type=int, default=None, help="worker processes for feature + rosu-pp-py extraction")
    args = parser.parse_args()
    if not (0.0 <= args.mlp_weight <= 1.0):
        parser.error("--mlp-weight must be in [0, 1]")

    extra_osu_dir = None if args.no_extra_osu_dir else args.extra_osu_dir
    device = clf_model.resolve_device(args.device)
    print(f"Training device: {device} | MLP blend weight: {args.mlp_weight:.2f}")

    X, Y, groups, ids = load_dataset(
        args.osu_dir,
        workers=args.workers,
        extra_osu_dir=extra_osu_dir,
        keep_multicategory=not args.clean_primary_multicategory,
        keep_extra_multicategory=args.keep_extra_multicategory,
    )
    xgb_models, mlp_models, oof_xgb, oof_mlp, oof = _run_cv_folds(
        X, Y, groups, ids, device=device, mlp_weight=args.mlp_weight
    )
    _report_and_save(args, extra_osu_dir, ids, Y, xgb_models, mlp_models, oof_xgb, oof_mlp, oof)


if __name__ == "__main__":
    main()
