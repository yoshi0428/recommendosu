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
    x = np.clip(x, -40.0, 40.0)
    return 1.0 / (1.0 + np.exp(-x))


def _silu(x):
    return x * _sigmoid(x)


def _layer_norm(x, weight, bias, eps=1e-5):
    mean = x.mean(axis=-1, keepdims=True)
    var = ((x - mean) ** 2).mean(axis=-1, keepdims=True)
    return (x - mean) / np.sqrt(var + eps) * weight + bias


_MLP_ARRAY_FIELDS = ("mean", "std", "w1", "b1", "ln1_w", "ln1_b", "w2", "b2", "ln2_w", "ln2_b", "w3", "b3")
_MLP_STATE_MAP = (
    ("w1", "0.weight"), ("b1", "0.bias"), ("ln1_w", "1.weight"), ("ln1_b", "1.bias"),
    ("w2", "4.weight"), ("b2", "4.bias"), ("ln2_w", "5.weight"), ("ln2_b", "5.bias"),
    ("w3", "8.weight"), ("b3", "8.bias"),
)


@dataclass
class NumpyMLP:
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

    def predict_proba(self, X):
        x = np.atleast_2d(np.asarray(X, dtype=np.float32))
        x = np.clip((x - self.mean) / self.std, -self.clip, self.clip)
        h = _silu(_layer_norm(x @ self.w1.T + self.b1, self.ln1_w, self.ln1_b))
        h = _silu(_layer_norm(h @ self.w2.T + self.b2, self.ln2_w, self.ln2_b))
        logits = h @ self.w3.T + self.b3
        return _sigmoid(logits).astype(np.float32)

    def save_npz(self, path):
        np.savez(
            path,
            **{k: getattr(self, k).astype(np.float32) for k in _MLP_ARRAY_FIELDS},
            clip=np.array(self.clip, dtype=np.float32),
        )

    @classmethod
    def load_npz(cls, path):
        with np.load(path, allow_pickle=False) as d:
            return cls(
                **{k: d[k].astype(np.float32) for k in _MLP_ARRAY_FIELDS},
                clip=float(d["clip"]) if "clip" in d else 8.0,
            )


def resolve_device(device=None):
    """Return 'cuda' if XGBoost GPU training works, otherwise 'cpu'."""
    if device is not None:
        return device
    try:
        probe = xgb.XGBClassifier(
            n_estimators=1,
            max_depth=1,
            tree_method="hist",
            device="cuda",
            multi_strategy="multi_output_tree",
        )
        probe.fit(np.zeros((4, 2), np.float32), np.array([[0, 1], [1, 0], [0, 1], [1, 0]], np.float32))
        return "cuda"
    except Exception:
        return "cpu"


def train_fold(X_train, Y_train, X_val, Y_val, device="cpu", random_state=0, **overrides):
    """Train one XGBoost fold with early stopping and return the CPU-ready model."""
    model = xgb.XGBClassifier(**{**DEFAULT_XGB_PARAMS, "device": device, "random_state": random_state, **overrides})
    model.fit(X_train, Y_train, eval_set=[(X_val, Y_val)], verbose=False)
    model.set_params(device="cpu")
    model.get_booster().set_param({"device": "cpu"})
    return model


def train_mlp_fold(X_train, Y_train, X_val, Y_val, device="cpu", random_state=0, **overrides):
    """
    Train one small 2-layer tabular MLP fold with StandardScaler + EMA and
    return a pure-NumPy NumpyMLP containing the best EMA weights.
    """
    import torch
    import torch.nn.functional as F
    from torch import nn

    cfg = {**DEFAULT_MLP_PARAMS, **overrides}
    torch_device = torch.device("cuda" if device == "cuda" and torch.cuda.is_available() else "cpu")
    X_train, X_val, Y_train, Y_val = (np.asarray(a, dtype=np.float32) for a in (X_train, X_val, Y_train, Y_val))

    mean = X_train.mean(axis=0).astype(np.float32)
    std = X_train.std(axis=0).astype(np.float32)
    std = np.where(std == 0.0, 1.0, std).astype(np.float32)
    clip = float(cfg["clip"])

    Xtr = torch.from_numpy(np.clip((X_train - mean) / std, -clip, clip)).to(torch_device)
    Xva = torch.from_numpy(np.clip((X_val - mean) / std, -clip, clip)).to(torch_device)
    Ytr = torch.from_numpy(Y_train).to(torch_device)
    Yva = torch.from_numpy(Y_val).to(torch_device)

    torch.manual_seed(random_state)
    h1, h2 = int(cfg["hidden1"]), int(cfg["hidden2"])
    dropout = float(cfg["dropout"])
    num_classes = Y_train.shape[1]

    net = nn.Sequential(
        nn.Linear(X_train.shape[1], h1),
        nn.LayerNorm(h1),
        nn.SiLU(),
        nn.Dropout(dropout),
        nn.Linear(h1, h2),
        nn.LayerNorm(h2),
        nn.SiLU(),
        nn.Dropout(dropout * 0.8),
        nn.Linear(h2, num_classes),
    ).to(torch_device)

    ema = torch.optim.swa_utils.AveragedModel(
        net, multi_avg_fn=torch.optim.swa_utils.get_ema_multi_avg_fn(float(cfg["ema_decay"]))
    )
    opt = torch.optim.AdamW(net.parameters(), lr=float(cfg["lr"]), weight_decay=float(cfg["weight_decay"]))
    epochs = int(cfg["epochs"])
    batch_size = int(cfg["batch_size"])
    patience = int(cfg["patience"])
    sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, T_max=max(epochs, 1), eta_min=float(cfg["lr"]) * 0.02)

    best_loss, best_state, bad_epochs = float("inf"), None, 0
    for _ in range(epochs):
        net.train()
        perm = torch.randperm(len(Xtr), device=torch_device)
        for s in range(0, len(Xtr), batch_size):
            idx = perm[s : s + batch_size]
            loss = F.binary_cross_entropy_with_logits(net(Xtr[idx]), Ytr[idx])
            opt.zero_grad(set_to_none=True)
            loss.backward()
            opt.step()
            ema.update_parameters(net)
        sched.step()

        ema.module.eval()
        with torch.no_grad():
            val_loss = float(F.binary_cross_entropy_with_logits(ema.module(Xva), Yva))
        if val_loss < best_loss - 1e-4:
            best_loss = val_loss
            best_state = copy.deepcopy(ema.module.state_dict())
            bad_epochs = 0
        else:
            bad_epochs += 1
            if bad_epochs >= patience:
                break

    if best_state is None:
        best_state = ema.module.state_dict()

    weights = {name: best_state[key].detach().cpu().numpy().astype(np.float32) for name, key in _MLP_STATE_MAP}
    return NumpyMLP(mean=mean, std=std, clip=clip, **weights)


def predict(models, X, mlp_models=None, mlp_weight=DEFAULT_MLP_WEIGHT):
    """
    Return mean per-slot probabilities [N, K] averaged across fold models.
    When mlp_models is provided, blends (1 - mlp_weight) * XGB + mlp_weight * MLP.
    """
    X = np.atleast_2d(np.asarray(X, dtype=np.float32))
    p_xgb = np.mean([np.asarray(m.predict_proba(X), dtype=np.float32) for m in models], axis=0)
    if not mlp_models or mlp_weight <= 0.0:
        return p_xgb
    p_mlp = np.mean([m.predict_proba(X) for m in mlp_models], axis=0)
    w = float(mlp_weight)
    return ((1.0 - w) * p_xgb + w * p_mlp).astype(np.float32)


def save(model_dir, models, classes, feature_names=FEATURE_NAMES, info=None, mlp_models=None, mlp_weight=DEFAULT_MLP_WEIGHT):
    """Save fold XGBoost models (.ubj), optional NumpyMLP weights (.npz), and config.json."""
    model_dir = Path(model_dir)
    model_dir.mkdir(parents=True, exist_ok=True)
    for old in list(model_dir.glob("model_*.ubj")) + list(model_dir.glob("mlp_*.npz")):
        old.unlink()
    for i, model in enumerate(models):
        model.save_model(model_dir / f"model_{i}.ubj")
    mlp_models = list(mlp_models) if mlp_models else []
    for i, mlp in enumerate(mlp_models):
        mlp.save_npz(model_dir / f"mlp_{i}.npz")
    config = {
        "model_type": MODEL_TYPE if mlp_models else "xgboost_multi_output",
        "classes": list(classes),
        "feature_names": list(feature_names),
        "mlp_weight": float(mlp_weight) if mlp_models else 0.0,
        "info": info or {},
    }
    (model_dir / "config.json").write_text(json.dumps(config, indent=2))


def load(model_dir):
    """Load saved XGBoost fold models, optional NumpyMLP models, and config.json."""
    model_dir = Path(model_dir)
    config = json.loads((model_dir / "config.json").read_text())
    if config.get("feature_names") != list(FEATURE_NAMES):
        raise ValueError(f"{model_dir} was trained with different inputs than features.py builds; retrain it")
    paths = sorted(model_dir.glob("model_*.ubj"))
    if not paths:
        raise FileNotFoundError(f"no model_*.ubj in {model_dir}")
    models = []
    for path in paths:
        model = xgb.XGBClassifier(device="cpu")
        model.load_model(path)
        model.set_params(device="cpu")
        model.get_booster().set_param({"device": "cpu"})
        models.append(model)
    mlp_paths = sorted(model_dir.glob("mlp_*.npz"))
    mlp_models = [NumpyMLP.load_npz(path) for path in mlp_paths]
    return models, mlp_models, config
