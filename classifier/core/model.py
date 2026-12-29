"""
50/50 ensemble of multi-output XGBoost and a small 2-layer tabular MLP for
tournament beatmap slots (NM1-NM5).

- Each fold trains one joint XGBClassifier (multi_strategy="multi_output_tree")
  and one small MLP (297 -> 256 -> 128 -> K, LayerNorm + SiLU + EMA).
- PyTorch is imported lazily only during MLP training (train_mlp_fold).
- At inference time, MLP weights are loaded from portable .npz files and
  evaluated in pure NumPy (NumpyMLP), so prediction requires only numpy and
  xgboost — no PyTorch dependency.
"""

import copy
from dataclasses import dataclass
import json
from pathlib import Path

import numpy as np
import xgboost as xgb

from classifier.core.features import FEATURE_NAMES

MODEL_TYPE = "xgboost_mlp_blend"
DEFAULT_MLP_WEIGHT = 0.5

DEFAULT_XGB_PARAMS = {
    "n_estimators": 2000,
    "max_depth": 6,
    "learning_rate": 0.03,
    "subsample": 0.8,
    "colsample_bytree": 0.5,
    "min_child_weight": 8,
    "reg_alpha": 1.0,
    "reg_lambda": 5.0,
    "early_stopping_rounds": 60,
    "multi_strategy": "multi_output_tree",
    "tree_method": "hist",
    "eval_metric": "logloss",
}

DEFAULT_MLP_PARAMS = {
    "hidden1": 256,
    "hidden2": 128,
    "dropout": 0.3,
    "epochs": 70,
    "batch_size": 128,
    "lr": 1e-3,
    "weight_decay": 2e-2,
    "ema_decay": 0.99,
    "patience": 12,
    "clip": 8.0,
}


def _sigmoid(x):
    # Clip logits to [-40, 40] to avoid exp() overflow;
    # beyond +-40 sigmoid already saturates in float32/float64.
    x = np.clip(x, -40.0, 40.0)
    return 1.0 / (1.0 + np.exp(-x))


def _silu(x):
    return x * _sigmoid(x)


def _layer_norm(x, weight, bias, eps=1e-5):
    mean = x.mean(axis=-1, keepdims=True)
    var = ((x - mean) ** 2).mean(axis=-1, keepdims=True)
    return (x - mean) / np.sqrt(var + eps) * weight + bias


_MLP_ARRAY_FIELDS = (
    "mean", "std", "w1", "b1", "ln1_w", "ln1_b",
    "w2", "b2", "ln2_w", "ln2_b", "w3", "b3",
)
# WARNING: state_dict keys (0, 1, 4, 5, 8) are tightly coupled to the exact
# nn.Sequential layer indices in train_mlp_fold().
_MLP_STATE_MAP = (
    ("w1", "0.weight"), ("b1", "0.bias"), ("ln1_w", "1.weight"), ("ln1_b", "1.bias"),
    ("w2", "4.weight"), ("b2", "4.bias"), ("ln2_w", "5.weight"), ("ln2_b", "5.bias"),
    ("w3", "8.weight"), ("b3", "8.bias"),
)


@dataclass
class NumpyMLP:  # pylint: disable=too-many-instance-attributes
    """Pure-NumPy forward pass for the trained 2-layer LayerNorm+SiLU MLP."""

    mean: np.ndarray
    std: np.ndarray
    w1: np.ndarray
    b1: np.ndarray
    ln1_w: np.ndarray
    ln1_b: np.ndarray
    w2: np.ndarray
    b2: np.ndarray
    ln2_w: np.ndarray
    ln2_b: np.ndarray
    w3: np.ndarray
    b3: np.ndarray
    clip: float = 8.0

    def predict_proba(self, features):
        """Return `(N, K)` independent per-class sigmoid probabilities."""
        x = np.atleast_2d(np.asarray(features, dtype=np.float32))
        x = np.clip((x - self.mean) / self.std, -self.clip, self.clip)
        h = _silu(_layer_norm(x @ self.w1.T + self.b1, self.ln1_w, self.ln1_b))
        h = _silu(_layer_norm(h @ self.w2.T + self.b2, self.ln2_w, self.ln2_b))
        logits = h @ self.w3.T + self.b3
        return _sigmoid(logits).astype(np.float32)

    def save_npz(self, path):
        """Serialize all MLP arrays and `clip` to a portable `.npz` archive."""
        np.savez(
            path,
            **{k: getattr(self, k).astype(np.float32) for k in _MLP_ARRAY_FIELDS},
            clip=np.array(self.clip, dtype=np.float32),
        )

    @classmethod
    def load_npz(cls, path):
        """Load a `NumpyMLP` from a `.npz` archive saved by `save_npz`."""
        with np.load(path, allow_pickle=False) as d:
            model = cls(
                **{k: d[k].astype(np.float32) for k in _MLP_ARRAY_FIELDS},
                clip=float(d["clip"]) if "clip" in d else 8.0,
            )
        return model


def resolve_device(device=None):
    """Select `"cuda"` or `"cpu"`, probing XGBoost `multi_output_tree` on CUDA when `device` is `None`."""
    if device is not None:
        return device
    try:
        # Probe multi_output_tree specifically: some builds/GPUs fail only on
        # multi-output histograms.
        probe = xgb.XGBClassifier(
            n_estimators=1,
            max_depth=1,
            tree_method="hist",
            device="cuda",
            multi_strategy="multi_output_tree",
        )
        probe_y = np.array([[0, 1], [1, 0], [0, 1], [1, 0]], np.float32)
        probe.fit(np.zeros((4, 2), np.float32), probe_y)
        return "cuda"
    except (xgb.core.XGBoostError, RuntimeError, OSError, ValueError):
        return "cpu"


def train_fold(  # pylint: disable=too-many-arguments
    x_train, y_train, x_val, y_val, *, device="cpu", random_state=0, **overrides
):
    """Train one multi-output XGBoost fold with early stopping and switch it to CPU."""
    params = {**DEFAULT_XGB_PARAMS, "device": device, "random_state": random_state, **overrides}
    model = xgb.XGBClassifier(**params)
    model.fit(x_train, y_train, eval_set=[(x_val, y_val)], verbose=False)
    # Force CPU device before returning/saving so inference on CPU-only hosts
    # avoids CUDA warnings or errors.
    model.set_params(device="cpu")
    model.get_booster().set_param({"device": "cpu"})
    return model


def _build_mlp_module(input_dim, num_classes, cfg, torch_device):
    """Construct the 2-layer LayerNorm+SiLU MLP matching `_MLP_STATE_MAP`."""
    from torch import nn  # pylint: disable=import-outside-toplevel

    h1, h2 = int(cfg["hidden1"]), int(cfg["hidden2"])
    dropout = float(cfg["dropout"])
    # Keep module positions synchronized with _MLP_STATE_MAP (0, 1, 4, 5, 8).
    return nn.Sequential(
        nn.Linear(input_dim, h1),
        nn.LayerNorm(h1),
        nn.SiLU(),
        nn.Dropout(dropout),
        nn.Linear(h1, h2),
        nn.LayerNorm(h2),
        nn.SiLU(),
        nn.Dropout(dropout * 0.8),
        nn.Linear(h2, num_classes),
    ).to(torch_device)


def _fit_mlp_ema(net, train_tensors, val_tensors, cfg, torch_device):
    """Run AdamW + cosine schedule + EMA early-stopping loop and return best state_dict."""
    import torch  # pylint: disable=import-outside-toplevel
    import torch.nn.functional as F  # pylint: disable=import-outside-toplevel

    x_tr, y_tr = train_tensors
    x_va, y_va = val_tensors
    ema_fn = torch.optim.swa_utils.get_ema_multi_avg_fn(float(cfg["ema_decay"]))
    ema = torch.optim.swa_utils.AveragedModel(net, multi_avg_fn=ema_fn)
    opt = torch.optim.AdamW(
        net.parameters(), lr=float(cfg["lr"]), weight_decay=float(cfg["weight_decay"])
    )
    epochs, batch_size, patience = int(cfg["epochs"]), int(cfg["batch_size"]), int(cfg["patience"])
    sched = torch.optim.lr_scheduler.CosineAnnealingLR(
        opt, T_max=max(epochs, 1), eta_min=float(cfg["lr"]) * 0.02
    )

    best_loss, best_state, bad_epochs = float("inf"), None, 0
    for _ in range(epochs):
        net.train()
        perm = torch.randperm(len(x_tr), device=torch_device)
        for start in range(0, len(x_tr), batch_size):
            idx = perm[start : start + batch_size]
            loss = F.binary_cross_entropy_with_logits(net(x_tr[idx]), y_tr[idx])
            opt.zero_grad(set_to_none=True)
            loss.backward()
            opt.step()
            ema.update_parameters(net)
        sched.step()

        ema.module.eval()
        with torch.no_grad():
            val_loss = float(F.binary_cross_entropy_with_logits(ema.module(x_va), y_va))
        if val_loss < best_loss - 1e-4:
            best_loss = val_loss
            best_state = copy.deepcopy(ema.module.state_dict())
            bad_epochs = 0
        else:
            bad_epochs += 1
            if bad_epochs >= patience:
                break

    return ema.module.state_dict() if best_state is None else best_state


def train_mlp_fold(  # pylint: disable=too-many-arguments
    x_train, y_train, x_val, y_val, *, device="cpu", random_state=0, **overrides
):
    """Train one 2-layer tabular MLP fold (lazy PyTorch import) and export EMA weights to `NumpyMLP`."""
    import torch  # pylint: disable=import-outside-toplevel

    cfg = {**DEFAULT_MLP_PARAMS, **overrides}
    use_cuda = device == "cuda" and torch.cuda.is_available()
    torch_device = torch.device("cuda" if use_cuda else "cpu")
    x_train, x_val, y_train, y_val = (
        np.asarray(a, dtype=np.float32) for a in (x_train, x_val, y_train, y_val)
    )

    mean = x_train.mean(axis=0).astype(np.float32)
    std = x_train.std(axis=0).astype(np.float32)
    std = np.where(np.isclose(std, 0.0), 1.0, std).astype(np.float32)
    clip = float(cfg["clip"])

    x_tr = torch.from_numpy(np.clip((x_train - mean) / std, -clip, clip)).to(torch_device)
    x_va = torch.from_numpy(np.clip((x_val - mean) / std, -clip, clip)).to(torch_device)
    y_tr = torch.from_numpy(y_train).to(torch_device)
    y_va = torch.from_numpy(y_val).to(torch_device)

    torch.manual_seed(random_state)
    net = _build_mlp_module(x_train.shape[1], y_train.shape[1], cfg, torch_device)
    best_state = _fit_mlp_ema(net, (x_tr, y_tr), (x_va, y_va), cfg, torch_device)

    weights = {
        name: best_state[key].detach().cpu().numpy().astype(np.float32)
        for name, key in _MLP_STATE_MAP
    }
    return NumpyMLP(mean=mean, std=std, clip=clip, **weights)


def predict(models, features, mlp_models=None, mlp_weight=DEFAULT_MLP_WEIGHT):
    """Predict mean per-slot probabilities across folds, blended with `mlp_models` when provided."""
    x_arr = np.atleast_2d(np.asarray(features, dtype=np.float32))
    p_xgb = np.mean(
        [np.asarray(m.predict_proba(x_arr), dtype=np.float32) for m in models], axis=0
    )
    if mlp_models is None or len(mlp_models) == 0 or mlp_weight <= 0.0:
        return p_xgb
    p_mlp = np.mean([m.predict_proba(x_arr) for m in mlp_models], axis=0)
    w = float(mlp_weight)
    return ((1.0 - w) * p_xgb + w * p_mlp).astype(np.float32)


def save(  # pylint: disable=too-many-arguments
    model_dir,
    models,
    classes,
    feature_names=None,
    *,
    info=None,
    mlp_models=None,
    mlp_weight=DEFAULT_MLP_WEIGHT,
):
    """Save fold XGBoost (`.ubj`), optional `NumpyMLP` (`.npz`), and `config.json`."""
    if feature_names is None:
        feature_names = FEATURE_NAMES
    model_dir = Path(model_dir)
    model_dir.mkdir(parents=True, exist_ok=True)
    # Remove stale fold files so retraining with fewer folds or without MLP
    # never loads leftover weights.
    for old in list(model_dir.glob("model_*.ubj")) + list(model_dir.glob("mlp_*.npz")):
        old.unlink()
    for i, model in enumerate(models):
        model.save_model(model_dir / f"model_{i}.ubj")
    mlp_list = list(mlp_models) if mlp_models is not None else []
    for i, mlp in enumerate(mlp_list):
        mlp.save_npz(model_dir / f"mlp_{i}.npz")
    config = {
        "model_type": MODEL_TYPE if mlp_list else "xgboost_multi_output",
        "classes": list(classes),
        "feature_names": list(feature_names),
        "mlp_weight": float(mlp_weight) if mlp_list else 0.0,
        "info": info or {},
    }
    (model_dir / "config.json").write_text(json.dumps(config, indent=2))


def load(model_dir):
    """Load saved CPU-pinned XGBoost fold models, optional `NumpyMLP` models, and `config.json`."""
    model_dir = Path(model_dir)
    config = json.loads((model_dir / "config.json").read_text())
    if config.get("feature_names") != list(FEATURE_NAMES):
        raise ValueError(
            f"{model_dir} was trained with different inputs than features.py builds; retrain it"
        )
    paths = sorted(model_dir.glob("model_*.ubj"))
    if not paths:
        raise FileNotFoundError(f"no model_*.ubj in {model_dir}")
    models = []
    for path in paths:
        # Pin loaded boosters to CPU so GPU-trained artifacts work identically on CPU-only hosts.
        model = xgb.XGBClassifier(device="cpu")
        model.load_model(path)
        model.set_params(device="cpu")
        model.get_booster().set_param({"device": "cpu"})
        models.append(model)
    mlp_paths = sorted(model_dir.glob("mlp_*.npz"))
    mlp_models = [NumpyMLP.load_npz(path) for path in mlp_paths]
    if float(config.get("mlp_weight", 0.0)) > 0.0 and len(mlp_models) != len(models):
        raise FileNotFoundError(
            f"expected {len(models)} mlp_*.npz in {model_dir} (mlp_weight={config['mlp_weight']}), found {len(mlp_models)}"
        )
    return models, mlp_models, config
