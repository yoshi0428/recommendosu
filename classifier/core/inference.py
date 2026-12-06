"""
Run the trained single-pass XGBoost + SmallMLP classifier (classifier/core/model.py)
on one beatmap.

catalog/db_setup/precompute_nm1-5.py uses it (for all
NM variants in the recommender database), and so does
classifier/classify_beatmap.py (one map at a time). Both training and
prediction build features via classifier/core/features.py:extract_features(), and
inference runs on CPU with only numpy and xgboost (no PyTorch required).
"""

from dataclasses import dataclass, field
from pathlib import Path

import numpy as np

from classifier.core import features, model as clf_model

MODEL_DIR = Path(__file__).resolve().parents[1] / "models/classifier"

# The mods of the beatmap_variants rows that classify() needs.
STAT_MODS = features.STAT_MODS


class UnclassifiableBeatmap(Exception):
    """The map is not osu!standard or has too few usable hit objects / no timing point."""


@dataclass
class Classifier:
    """Loaded fold ensemble bundle used for beatmap slot inference.

    Attributes:
        models (list[xgb.XGBClassifier]): Multi-output XGBoost model per fold.
        classes (list[str]): Ordered slot labels (e.g. `["NM1", ..., "NM5"]`).
        feature_names (list[str]): Ordered feature names (`features.FEATURE_NAMES`).
        mlp_models (list[NumpyMLP]): Optional pure-NumPy SmallMLP per fold.
        mlp_weight (float): Blend weight for `mlp_models` in `[0, 1]`.
    """

    models: list
    classes: list
    feature_names: list
    mlp_models: list = field(default_factory=list)
    mlp_weight: float = clf_model.DEFAULT_MLP_WEIGHT


def load_classifier(model_dir=MODEL_DIR):
    """Load the saved XGBoost + SmallMLP fold models into a `Classifier`.

    Args:
        model_dir (str | Path): Directory containing `config.json`, `model_*.ubj`,
            and optional `mlp_*.npz` files. Defaults to `MODEL_DIR`.

    Returns:
        Classifier: Ready-to-run CPU classifier bundle.

    Raises:
        FileNotFoundError: If `config.json` or XGBoost fold files are missing.
        ValueError: If saved `feature_names` do not match `features.FEATURE_NAMES`.
    """
    models, mlp_models, config = clf_model.load(model_dir)
    return Classifier(
        models=models,
        classes=config["classes"],
        feature_names=config["feature_names"],
        mlp_models=mlp_models,
        mlp_weight=float(config.get("mlp_weight", clf_model.DEFAULT_MLP_WEIGHT if mlp_models else 0.0)),
    )


def model_inputs(file_path, stats_by_mod):
    """Extract the single-pass feature vector for one beatmap.

    Args:
        file_path (str | Path): Path to the beatmap's `.osu` file.
        stats_by_mod (Mapping[str, Mapping[str, float | int | None]] | None):
            Per-mod variant statistics for `STAT_MODS`.

    Returns:
        np.ndarray: 1-D `float32` feature vector matching `features.FEATURE_NAMES`.

    Raises:
        UnclassifiableBeatmap: If the map is not osu!standard, has fewer than 4
            objects, or has no uninherited timing point.
        OSError: If `file_path` cannot be read.
    """
    row = features.extract_features(file_path, stats_by_mod)
    if row is None:
        raise UnclassifiableBeatmap("Not an osu!standard map with at least 4 objects and a timing point")
    return row


def classify_batch(classifier, feature_rows):
    """Classify a batch of feature vectors in a single ensemble pass.

    Args:
        classifier (Classifier): Loaded classifier returned by `load_classifier()`.
        feature_rows (np.ndarray | Sequence[np.ndarray]): 2-D array `(N, F)` or
            sequence of feature vectors matching `classifier.feature_names`.

    Returns:
        list[dict]: One prediction dict per input row with keys:
            - `"label"` (`str`): Highest-probability slot label.
            - `"probabilities"` (`dict[str, float]`): Normalized probabilities
              summing to 1.0 (uniform fallback if raw slot probabilities sum to 0).
            - `"slot_probabilities"` (`dict[str, float]`): Independent multi-label
              sigmoid probabilities per slot.
    """
    X = np.atleast_2d(np.asarray(feature_rows, dtype=np.float32))
    if len(X) == 0:
        return []

    slot_probs = clf_model.predict(
        classifier.models,
        X,
        mlp_models=classifier.mlp_models,
        mlp_weight=classifier.mlp_weight,
    )
    totals = slot_probs.sum(axis=1, keepdims=True)
    # Fall back to a uniform distribution when totals == 0 so normalization never emits NaN.
    uniform = np.full_like(slot_probs, 1.0 / slot_probs.shape[1])
    probs = np.divide(slot_probs, totals, out=uniform, where=totals > 0)

    classes = classifier.classes
    top_indices = np.argmax(slot_probs, axis=1)
    return [
        {
            "label": classes[int(top_idx)],
            "probabilities": {label: float(p) for label, p in zip(classes, row_p)},
            "slot_probabilities": {label: float(p) for label, p in zip(classes, row_sp)},
        }
        for top_idx, row_p, row_sp in zip(top_indices, probs, slot_probs)
    ]


def classify(classifier, file_path, stats_by_mod):
    """Extract features and classify a single beatmap.

    Args:
        classifier (Classifier): Loaded classifier returned by `load_classifier()`.
        file_path (str | Path): Path to the beatmap's `.osu` file.
        stats_by_mod (Mapping[str, Mapping[str, float | int | None]] | None):
            Per-mod variant statistics (`{"NM": ..., "HD": ..., "HR": ..., "DT": ...}`).

    Returns:
        dict: Prediction dict with keys `"label"` (`str`), `"probabilities"`
            (`dict[str, float]`, normalized to sum to 1.0), and
            `"slot_probabilities"` (`dict[str, float]`, independent per-slot
            probabilities since a map may fit multiple slots).

    Raises:
        UnclassifiableBeatmap: If the `.osu` file cannot be classified.
        OSError: If `file_path` cannot be read.
    """
    row = model_inputs(file_path, stats_by_mod)
    return classify_batch(classifier, row[None, :])[0]
