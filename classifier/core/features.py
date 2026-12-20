"""
Single-pass feature extraction for the tournament beatmap classifier.

Both training (train_classifier.py) and prediction (classifier/core/inference.py) call
extract_features(path, stats_by_mod). Feature names (VARIANT_FEATURES,
OSU_FEATURES, FEATURE_NAMES) are derived directly from the ordered feature
builders so names and values cannot drift out of sync.
"""

import math
import re
from pathlib import Path

import numpy as np

from catalog.db_setup.parser import decode_osu_bytes

# Mods read from beatmap_variants for cross-mod sensitivity features.
STAT_MODS = ("NM", "HD", "HR", "DT")

# Variant columns expected in each stats_by_mod[mod] mapping.
VARIANT_STATS = (
    "ar", "od", "circle_size", "star_rating", "bpm", "max_combo",
    "length_seconds", "object_count", "pp", "pp_aim", "pp_speed", "pp_acc",
)

# Musical beat subdivisions for rhythm-snap classification.
_SNAP_TARGETS = np.array([1.0, 0.5, 1.0 / 3.0, 0.25, 1.0 / 6.0, 0.125, 0.75, 1.5, 2.0], dtype=np.float64)
_SNAP_NAMES = ("1_1", "1_2", "1_3", "1_4", "1_6", "1_8", "3_4", "3_2", "2_1")
_SLIDER_PT_RE = re.compile(r"^(-?\d+(?:\.\d+)?):(-?\d+(?:\.\d+)?)$")


def read_osu_text(path):
    """Read and decode a `.osu` beatmap file into text.

    Args:
        path (str | Path): Filesystem path to the `.osu` file.

    Returns:
        str: Decoded file contents (UTF-16, UTF-8 with optional BOM, or latin-1).

    Raises:
        OSError: If the file cannot be opened or read.
    """
    return decode_osu_bytes(Path(path).read_bytes())


def beatmapset_id(path):
    """Extract a grouping key for the beatmapset of a `.osu` file.

    Used to keep all difficulties of the same beatmapset in one CV fold.

    Args:
        path (str | Path): Filesystem path to the `.osu` file.

    Returns:
        str: Positive `BeatmapSetID` string when present, otherwise
            `"map-<stem>"` as a per-file fallback.

    Raises:
        OSError: If the file cannot be read.
    """
    match = re.search(r"^BeatmapSetID\s*:\s*(-?\d+)", read_osu_text(path), re.M)
    return match.group(1) if match and int(match.group(1)) > 0 else f"map-{Path(path).stem}"


def _to_f32(values):
    # Replace NaN/Inf and clip extreme values so malformed maps cannot destabilize MLP scaling or tree splits.
    arr = np.nan_to_num(np.fromiter(values, dtype=np.float64), nan=0.0, posinf=0.0, neginf=0.0)
    return np.clip(arr, -1e5, 1e5).astype(np.float32)


def _add_dist(out, prefix, arr, qs):
    """Record mean, std, and requested percentiles of arr under prefix_*."""
    out[f"{prefix}_mean"] = float(arr.mean())
    out[f"{prefix}_std"] = float(arr.std())
    pcts = np.percentile(arr, qs) if len(arr) else np.zeros(len(qs))
    for q, val in zip(qs, pcts):
        out[f"{prefix}_p{q}"] = float(val)


def _add_runs(out, prefix, mask):
    """Record contiguous-True run statistics under run_<prefix>_*."""
    n = len(mask)
    if n == 0 or not mask.any():
        vals = (0.0,) * 8
    else:
        padded = np.zeros(n + 2, dtype=np.int8)
        padded[1:-1] = mask
        diffs = np.diff(padded)
        lens = (np.flatnonzero(diffs == -1) - np.flatnonzero(diffs == 1)).astype(np.float64)
        vals = (
            float(mask.mean()),
            float(len(lens)) / n,
            float(lens.mean()),
            float(lens.max()),
            float(np.percentile(lens, 90)),
            float((lens >= 4).sum()) / n,
            float((lens >= 8).sum()) / n,
            float(lens[lens >= 15].sum()) / n,
        )
    for k, v in zip(("frac", "cnt_rate", "mean", "max", "p90", "ge4_rate", "ge8_rate", "ge15_frac"), vals):
        out[f"run_{prefix}_{k}"] = v


def _add_cond(out, prefix, mask, dist, vel_head, vel_gap, cos_ang, valid_ang):
    """Record geometry/velocity/angle stats conditioned on a boolean move mask."""
    keys = ("d_mean", "d_std", "d_p90", "v_mean", "v_p90", "vg_mean", "vg_p90", "cos_mean", "cos_std", "sharp_frac")
    if mask.sum() < 3:
        vals = (0.0,) * len(keys)
    else:
        d_m, v_m, vg_m = dist[mask], vel_head[mask], vel_gap[mask]
        a_mask = mask & valid_ang
        c_m = cos_ang[a_mask] if a_mask.sum() >= 2 else np.zeros(1)
        vals = (
            float(d_m.mean()), float(d_m.std()), float(np.percentile(d_m, 90)),
            float(v_m.mean()), float(np.percentile(v_m, 90)),
            float(vg_m.mean()), float(np.percentile(vg_m, 90)),
            float(c_m.mean()), float(c_m.std()), float((c_m < -0.25).mean()),
        )
    for k, v in zip(keys, vals):
        out[f"cond_{prefix}_{k}"] = v


def _parse_header_line(section, line, hdr):
    """Parse one `[General]` or `[Difficulty]` line into `hdr`. Returns `False` if non-standard mode."""
    if ":" not in line:
        return True
    key, val = line.split(":", 1)
    key = key.strip()
    if section == "General" and key == "Mode":
        try:
            mode = int(val)
        except ValueError:
            mode = 0
        return mode == 0
    if (section, key) in hdr:
        try:
            hdr[(section, key)] = float(val)
        except ValueError:
            pass
    return True


def _parse_kiai_flag(parts):
    if len(parts) < 8:
        return 0
    try:
        return int(float(parts[7])) & 1
    except ValueError:
        return 0


def _parse_timing_point_line(line, timing, state):
    """Parse one `[TimingPoints]` line into `timing` and update kiai/line counters in `state`."""
    parts = line.split(",")
    if len(parts) < 2:
        return
    try:
        t, bl = float(parts[0]), float(parts[1])
    except ValueError:
        return

    uninherited = len(parts) < 7 or parts[6].strip() == "1"
    kiai = _parse_kiai_flag(parts)
    if kiai != state["prev_kiai"]:
        state["kiai_changes"] += 1
        state["prev_kiai"] = kiai

    if uninherited and bl > 0:
        timing.append((t, bl, None))
        state["n_uninherited"] += 1
    elif bl < 0:
        # Inherited green lines encode SV as -100 / beatLength, clamped to osu!'s [0.1, 10.0] bounds.
        timing.append((t, None, min(10.0, max(0.1, -100.0 / bl))))
        state["n_inherited"] += 1


def _populate_slider_fields(obj, parts, x, y):
    """Populate slider-specific geometry fields on a parsed hit object dict."""
    curve_str = parts[5]
    points = [
        m.groups()
        for token in curve_str.split("|")
        if (m := _SLIDER_PT_RE.match(token))
    ]
    last_x, last_y = (float(points[-1][0]), float(points[-1][1])) if points else (x, y)
    try:
        slides, length = max(1, int(float(parts[6]))), max(0.0, float(parts[7]))
    except ValueError:
        slides, length = 1, 0.0

    dx, dy = last_x - x, last_y - y
    straight = math.hypot(dx, dy)
    # Control points can extend past the declared slider pixel length; scale tail back to length.
    if straight > length > 0:
        dx, dy = dx * length / straight, dy * length / straight

    obj.update(
        kind=1, slides=slides, length=length,
        curve_type=curve_str[0] if curve_str else "L",
        ctrl_pts=len(points), straight=straight,
    )
    # Odd slide counts finish at the slider tail; even repeat counts return to the head.
    obj["ex"], obj["ey"] = (x + dx, y + dy) if slides % 2 == 1 else (x, y)


def _parse_hit_object_line(line):
    """Parse one `[HitObjects]` line into an object dict, or return `None` if malformed."""
    parts = line.split(",")
    if len(parts) < 4:
        return None
    try:
        x, y, t, kind = float(parts[0]), float(parts[1]), float(parts[2]), int(parts[3])
    except ValueError:
        return None

    # osu! HitObject type bitmask: bit 1 (& 2) = slider, bit 2 (& 4) = new combo, bit 3 (& 8) = spinner.
    obj = {
        "x": x, "y": y, "t": t, "nc": 1.0 if (kind & 4) else 0.0,
        "kind": 0, "ex": x, "ey": y, "slides": 0, "length": 0.0,
        "end_t": t, "curve_type": "", "ctrl_pts": 0, "straight": 0.0,
    }
    if (kind & 2) and len(parts) >= 8:
        _populate_slider_fields(obj, parts, x, y)
    elif kind & 8:
        obj["kind"] = 2
        try:
            obj["end_t"] = float(parts[5])
        except (ValueError, IndexError):
            pass
        obj["ex"], obj["ey"] = 256.0, 192.0
    return obj


def _resolve_object_timings(objects, timing, slider_multiplier):
    """Attach active beat length, SV, duration in beats, and end time to each object."""
    objects.sort(key=lambda item: item["t"])
    timing.sort(key=lambda p: p[0])

    beat_length = next(bl for _, bl, _ in timing if bl)
    velocity, k = 1.0, 0
    for o in objects:
        # +1 ms tolerance absorbs integer rounding discrepancies between timing points and hit objects.
        while k < len(timing) and timing[k][0] <= o["t"] + 1:
            if timing[k][1]:
                beat_length, velocity = timing[k][1], 1.0
            else:
                velocity = timing[k][2]
            k += 1
        o["bl"], o["sv"] = beat_length, velocity
        if o["kind"] == 1:
            o["dur_beats"] = min(64.0, o["length"] * o["slides"] / max(slider_multiplier * 100.0 * velocity, 1e-3))
            o["end_t"] = o["t"] + o["dur_beats"] * beat_length
        elif o["kind"] == 2:
            o["dur_beats"] = min(64.0, max(0.0, (o["end_t"] - o["t"]) / beat_length))
        else:
            o["dur_beats"] = 0.0


def _dispatch_osu_line(section, line, hdr, timing, timing_state, objects):
    """Route a non-header line to the appropriate `.osu` section parser. Returns `False` if non-standard."""
    if section in ("General", "Difficulty"):
        return _parse_header_line(section, line, hdr)
    if section == "TimingPoints":
        _parse_timing_point_line(line, timing, timing_state)
    elif section == "HitObjects":
        obj = _parse_hit_object_line(line)
        if obj is not None:
            objects.append(obj)
    return True


def _parse_osu_text(text):
    """Parse an osu!standard .osu file into timing-resolved objects and header settings."""
    section = None
    hdr = {
        ("General", "StackLeniency"): 0.7,
        ("Difficulty", "SliderMultiplier"): 1.4,
        ("Difficulty", "SliderTickRate"): 1.0,
        ("Difficulty", "HPDrainRate"): 5.0,
    }
    timing, objects = [], []
    timing_state = {"n_uninherited": 0, "n_inherited": 0, "kiai_changes": 0, "prev_kiai": 0}

    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("//"):
            continue
        if line.startswith("[") and line.endswith("]"):
            section = line[1:-1]
            continue

        if not _dispatch_osu_line(section, line, hdr, timing, timing_state, objects):
            return None

    if len(objects) < 4 or not any(bl for _, bl, _ in timing):
        return None

    slider_multiplier = hdr[("Difficulty", "SliderMultiplier")]
    _resolve_object_timings(objects, timing, slider_multiplier)

    return {
        "objects": objects,
        "slider_multiplier": slider_multiplier,
        "slider_tick_rate": hdr[("Difficulty", "SliderTickRate")],
        "stack_leniency": hdr[("General", "StackLeniency")],
        "hp_drain": hdr[("Difficulty", "HPDrainRate")],
        "n_uninherited": timing_state["n_uninherited"],
        "n_inherited": timing_state["n_inherited"],
        "kiai_changes": timing_state["kiai_changes"],
    }


def _compute_move_angles(dx, dy, dist):
    """Compute cosine of turn angles between consecutive non-zero moves."""
    n_moves = len(dist)
    cos_ang = np.zeros(n_moves, np.float64)
    valid_ang = np.zeros(n_moves, np.bool_)
    if n_moves > 1:
        valid = (dist[1:] > 1.0) & (dist[:-1] > 1.0)
        valid_ang[1:] = valid
        if valid.any():
            cos_ang[valid_ang] = np.clip(
                (dx[:-1][valid] * dx[1:][valid] + dy[:-1][valid] * dy[1:][valid])
                / (dist[1:][valid] * dist[:-1][valid]),
                -1.0,
                1.0,
            )
    return cos_ang, valid_ang


def _add_rhythm_features(out, beats_act, is_1_3):
    """Record beat-snap histogram and rhythm transition features."""
    snap_dists = np.abs(beats_act[:, None] - _SNAP_TARGETS[None, :])
    nearest_idx = snap_dists.argmin(axis=1)
    on_snap = snap_dists[np.arange(len(beats_act)), nearest_idx] < 0.045
    snap_fracs = [
        float(np.mean(np.logical_and(on_snap, nearest_idx == s)))
        for s in range(len(_SNAP_TARGETS))
    ]
    off_snap = float(np.mean(np.logical_not(on_snap)))
    snap_probs = np.array(snap_fracs + [off_snap], dtype=np.float64)
    snap_probs = snap_probs[snap_probs > 0]
    snap_entropy = float(-(snap_probs * np.log2(snap_probs)).sum()) if len(snap_probs) else 0.0

    snap_id = np.where(on_snap, nearest_idx, len(_SNAP_TARGETS))
    is_half_act = np.asarray(np.logical_and(on_snap, nearest_idx == 1), dtype=bool)
    is_quarter_act = np.asarray(np.logical_and(on_snap, nearest_idx == 3), dtype=bool)

    for name, val in zip(_SNAP_NAMES, snap_fracs):
        out[f"snap_{name}"] = val
    has_transitions = len(snap_id) > 1
    out.update({
        "off_snap": off_snap,
        # Indices 2, 4, 6 in _SNAP_TARGETS correspond to 1/3, 1/6, and 3/4 subdivisions.
        "complex_rhythm": snap_fracs[2] + snap_fracs[4] + snap_fracs[6] + off_snap,
        "snap_entropy": snap_entropy,
        "rhythm_switch": float((snap_id[1:] != snap_id[:-1]).mean()) if has_transitions else 0.0,
        "half_to_q": float((is_half_act[:-1] & is_quarter_act[1:]).mean()) if has_transitions else 0.0,
        "q_to_half": float((is_quarter_act[:-1] & is_half_act[1:]).mean()) if has_transitions else 0.0,
        "triplet_frac": float(is_1_3.mean()),
    })


_SLIDER_FEATURE_KEYS = (
    "sl_ratio", "sl_len_mean", "sl_len_std", "sl_len_p90", "sl_dur_mean", "sl_dur_std",
    "sl_dur_p10", "sl_dur_p90", "sl_buzz_frac", "sl_long_frac", "sl_rep_frac", "sl_rep_mean",
    "sl_rep_max", "sl_curv_mean", "sl_curv_std", "sl_curv_gt125", "sl_curv_gt200", "sl_ctrl_mean",
    "sl_ctrl_std", "sl_ctrl_ge4", "sl_type_B", "sl_type_P", "sl_type_L", "sl_sv_mean", "sl_sv_std",
    "sl_sv_iqr90_10", "sl_sv_max_min", "sl_tight_exit_beats", "sl_tight_exit_ms", "sl_exit_gap_med",
)


def _add_slider_features(out, objects, n_obj, gap, gap_beats, prev_is_slider):
    """Record slider shape, repeat, curvature, SV, and exit-gap features."""
    sliders = [o for o in objects if o["kind"] == 1]
    n_sl = len(sliders)
    if n_sl == 0:
        for k in _SLIDER_FEATURE_KEYS:
            out[k] = 0.0
        return

    sl_len = np.array([o["length"] for o in sliders], dtype=np.float64)
    sl_dur = np.array([o["dur_beats"] for o in sliders], dtype=np.float64)
    sl_rep = np.array([o["slides"] for o in sliders], dtype=np.float64)
    sl_str = np.array([o["straight"] for o in sliders], dtype=np.float64)
    sl_ctrl = np.array([o["ctrl_pts"] for o in sliders], dtype=np.float64)
    sl_sv = np.array([o["sv"] for o in sliders], dtype=np.float64)
    curv = np.ones_like(sl_len)
    # Guard against near-zero straight-line span on closed/looped sliders to prevent blow-up.
    np.divide(sl_len, sl_str, out=curv, where=sl_str > 5.0)
    curv = np.clip(curv, 1.0, 10.0)
    has_exit = prev_is_slider.any()
    out.update({
        "sl_ratio": n_sl / max(n_obj, 1),
        "sl_len_mean": float(sl_len.mean()), "sl_len_std": float(sl_len.std()), "sl_len_p90": float(np.percentile(sl_len, 90)),
        "sl_dur_mean": float(sl_dur.mean()), "sl_dur_std": float(sl_dur.std()),
        "sl_dur_p10": float(np.percentile(sl_dur, 10)), "sl_dur_p90": float(np.percentile(sl_dur, 90)),
        "sl_buzz_frac": float((sl_dur <= 0.26).mean()), "sl_long_frac": float((sl_dur >= 0.95).mean()),
        "sl_rep_frac": float((sl_rep > 1).mean()), "sl_rep_mean": float(sl_rep.mean()), "sl_rep_max": float(sl_rep.max()),
        "sl_curv_mean": float(curv.mean()), "sl_curv_std": float(curv.std()),
        "sl_curv_gt125": float((curv > 1.25).mean()), "sl_curv_gt200": float((curv > 2.0).mean()),
        "sl_ctrl_mean": float(sl_ctrl.mean()), "sl_ctrl_std": float(sl_ctrl.std()), "sl_ctrl_ge4": float((sl_ctrl >= 4).mean()),
        **{f"sl_type_{t}": sum(1 for o in sliders if o["curve_type"] == t) / n_sl for t in ("B", "P", "L")},
        "sl_sv_mean": float(sl_sv.mean()), "sl_sv_std": float(sl_sv.std()),
        "sl_sv_iqr90_10": float(np.percentile(sl_sv, 90) - np.percentile(sl_sv, 10)),
        "sl_sv_max_min": float(sl_sv.max() / max(sl_sv.min(), 0.1)),
        "sl_tight_exit_beats": float((gap_beats[prev_is_slider] <= 0.26).mean()) if has_exit else 0.0,
        "sl_tight_exit_ms": float((gap[prev_is_slider] <= 80.0).mean()) if has_exit else 0.0,
        "sl_exit_gap_med": float(np.median(gap_beats[prev_is_slider])) if has_exit else 0.0,
    })


def _add_density_layout_features(out, times, vel_act, dist_act, x_arr, y_arr):
    """Record windowed object density, rolling strain peaks, and playfield layout features."""
    dens_1s = np.asarray(
        np.searchsorted(times, times + 500.0) - np.searchsorted(times, times - 500.0),
        dtype=np.float64,
    )
    dens_4s = np.asarray(
        np.searchsorted(times, times + 2000.0) - np.searchsorted(times, times - 2000.0),
        dtype=np.float64,
    ) / 4.0
    if len(vel_act) >= 8:
        kernel = np.ones(8) / 8.0
        v_win, d_win = np.convolve(vel_act, kernel, mode="valid"), np.convolve(dist_act, kernel, mode="valid")
        v_p95, v_p50, v_max = float(np.percentile(v_win, 95)), float(np.percentile(v_win, 50)), float(v_win.max())
        d_p95, d_p50 = float(np.percentile(d_win, 95)), float(np.percentile(d_win, 50))
    else:
        v_p95 = v_p50 = v_max = d_p95 = d_p50 = 0.0

    center_dist = np.hypot(x_arr - 0.5, y_arr - 0.5)
    _add_dist(out, "dens1s", dens_1s, (75, 90, 95))
    out["dens1s_max"] = float(dens_1s.max())
    _add_dist(out, "dens4s", dens_4s, (90,))
    out["dens4s_max"] = float(dens_4s.max())
    out.update({
        "dens1s_peak_ratio": float(np.percentile(dens_1s, 95) / max(np.percentile(dens_1s, 50), 1.0)),
        "vwin_p95": v_p95, "vwin_p50": v_p50, "vwin_max": v_max, "vwin_peak_ratio": v_p95 / max(v_p50, 1e-4),
        "dwin_p95": d_p95, "dwin_p50": d_p50, "dwin_peak_ratio": d_p95 / max(d_p50, 1e-4),
        "x_std": float(x_arr.std()), "y_std": float(y_arr.std()),
        "edge_frac": float(((x_arr < 0.15) | (x_arr > 0.85) | (y_arr < 0.15) | (y_arr > 0.85)).mean()),
        "center_d_mean": float(center_dist.mean()), "center_d_std": float(center_dist.std()),
        "stacked_frac": float((dist_act < 10.0).mean()),
        "big_jump_frac": float((dist_act > 180.0).mean()),
        "huge_jump_frac": float((dist_act > 260.0).mean()),
    })


def _osu_feature_dict(parsed):
    """Build the ordered {feature_name: value} dict from _parse_osu_text() output."""
    objects = parsed["objects"]
    n_obj = len(objects)

    def _col(key, dtype: object = np.float64):
        return np.fromiter((o[key] for o in objects), dtype=dtype, count=n_obj)

    ox, oy, oex, oey = _col("x"), _col("y"), _col("ex"), _col("ey")
    times, end_t, bl_all = _col("t"), _col("end_t"), np.maximum(_col("bl"), 1.0)
    kinds = _col("kind", np.int8)

    dx, dy = ox[1:] - oex[:-1], oy[1:] - oey[:-1]
    dist = np.hypot(dx, dy)
    dt = np.maximum(times[1:] - times[:-1], 0.0)
    gap = np.maximum(times[1:] - end_t[:-1], 0.0)
    bl = bl_all[1:]
    beats, gap_beats = dt / bl, gap / bl
    bpm_arr, sv_arr = np.minimum(60000.0 / bl, 600.0), _col("sv")[1:]
    is_slider, prev_is_slider, is_spinner = kinds[1:] == 1, kinds[:-1] == 1, kinds[1:] == 2
    nc_arr, x_arr, y_arr = _col("nc")[1:], ox[1:] / 512.0, oy[1:] / 384.0
    cos_ang, valid_ang = _compute_move_angles(dx, dy, dist)

    # Exclude gaps >= 2s (breaks/intros) so timing and velocity distributions reflect active gameplay.
    active = dt < 2000.0
    sel = active if active.any() else slice(None)
    dt_act, gap_act, dist_act, beats_act = dt[sel], gap[sel], dist[sel], beats[sel]
    vel_head, vel_gap = dist / np.maximum(dt, 10.0), dist / np.maximum(gap, 10.0)
    vel_act, vel_gap_act = vel_head[sel], vel_gap[sel]
    dvel = np.abs(np.diff(vel_act)) if len(vel_act) > 1 else np.zeros(1)
    ddt = np.abs(np.diff(np.log1p(dt_act))) if len(dt_act) > 1 else np.zeros(1)

    is_1_4 = np.abs(beats - 0.25) < 0.045
    is_1_2 = np.abs(beats - 0.50) < 0.045
    is_1_3 = (np.abs(beats - 1.0 / 3.0) < 0.04) | (np.abs(beats - 1.0 / 6.0) < 0.03)
    # 1/4 stream speed cutoffs: 110ms (~136 BPM), 85ms (~176 BPM), 72ms (~208 BPM), 62ms (~242 BPM).
    is_fast_110, is_fast_85 = (dt > 1.0) & (dt <= 110.0), (dt > 1.0) & (dt <= 85.0)
    is_fast_72, is_fast_62 = (dt > 1.0) & (dt <= 72.0), (dt > 1.0) & (dt <= 62.0)

    # Effective 1/4-stream BPM: 4 notes per beat -> 60000 / (4 * dt) = 15000 / dt.
    eff_bpm_all = np.zeros_like(dt)
    np.divide(15000.0, dt, out=eff_bpm_all, where=dt > 10.0)
    eff_bpm_fast, eff_bpm_q = eff_bpm_all[is_fast_110], bpm_arr[is_1_4]

    sv_diffs = np.abs(np.diff(sv_arr)) if len(sv_arr) > 1 else np.zeros(1)
    bpm_diffs = np.abs(np.diff(bpm_arr)) if len(bpm_arr) > 1 else np.zeros(1)
    drain_sec = float(dt_act.sum() / 1000.0)
    total_sec = float(max((times[-1] - times[0]) / 1000.0, 1.0)) if n_obj >= 2 else 1.0

    out = {
        "slider_mult": parsed["slider_multiplier"],
        "slider_tick_rate": parsed["slider_tick_rate"],
        "stack_leniency": parsed["stack_leniency"],
        "hp_drain": parsed["hp_drain"],
        "n_uninherited": float(parsed["n_uninherited"]),
        "n_inherited": float(parsed["n_inherited"]),
        "inherited_per_obj": float(parsed["n_inherited"]) / max(n_obj, 1),
        "kiai_changes": float(parsed["kiai_changes"]),
        "drain_s": drain_sec,
        "drain_ratio": drain_sec / total_sec,
        "obj_per_drain_s": float(n_obj) / max(drain_sec, 1.0),
        "nc_ratio": float(nc_arr.mean()),
        "spinner_ratio": float(is_spinner.mean()),
        "bpm_mean": float(bpm_arr.mean()),
        "bpm_std": float(bpm_arr.std()),
        "bpm_min": float(bpm_arr.min()),
        "bpm_max": float(bpm_arr.max()),
        "bpm_span": float(bpm_arr.max() - bpm_arr.min()),
        "bpm_chg_rate": float((bpm_diffs > 1.0).mean()),
        "sv_mean": float(sv_arr.mean()),
        "sv_std": float(sv_arr.std()),
        "sv_diff_mean": float(sv_diffs.mean()),
        "sv_diff_max": float(sv_diffs.max()),
        "sv_chg_rate": float((sv_diffs > 0.05).mean()),
        "eff_bpm_fast_med": float(np.median(eff_bpm_fast)) if len(eff_bpm_fast) else 0.0,
        "eff_bpm_fast_p90": float(np.percentile(eff_bpm_fast, 90)) if len(eff_bpm_fast) else 0.0,
        "eff_bpm_q_mean": float(eff_bpm_q.mean()) if len(eff_bpm_q) else 0.0,
        "eff_bpm_q_p90": float(np.percentile(eff_bpm_q, 90)) if len(eff_bpm_q) else 0.0,
        "fast110_frac": float(is_fast_110.mean()),
        "fast85_frac": float(is_fast_85.mean()),
        "fast72_frac": float(is_fast_72.mean()),
        "fast62_frac": float(is_fast_62.mean()),
    }

    _add_dist(out, "dt", dt_act, (5, 10, 25, 50, 75, 90))
    _add_dist(out, "gap", gap_act, (10, 25, 50, 75, 90))
    _add_dist(out, "dist", dist_act, (10, 25, 50, 75, 90, 95))
    _add_dist(out, "vel", vel_act, (25, 50, 75, 90, 95))
    _add_dist(out, "vel_gap", vel_gap_act, (50, 75, 90, 95))
    _add_dist(out, "dvel", dvel, (90, 95))
    _add_dist(out, "ddt", ddt, (90,))

    cos_vals = cos_ang[valid_ang] if valid_ang.any() else np.zeros(1)
    _add_dist(out, "ang", np.arccos(cos_vals), (10, 25, 50, 75, 90))
    out["ang_flow"] = float((cos_vals > 0.7).mean())
    out["ang_mid1"] = float(((cos_vals > 0.0) & (cos_vals <= 0.7)).mean())
    out["ang_mid2"] = float(((cos_vals > -0.7) & (cos_vals <= 0.0)).mean())
    out["ang_sharp"] = float((cos_vals <= -0.7).mean())

    _add_rhythm_features(out, beats_act, is_1_3)

    for prefix, mask in (
        ("q", is_1_4), ("h", is_1_2), ("f85", is_fast_85),
        ("f72", is_fast_72), ("sl", is_slider), ("cont", (dt > 1.0) & (dt <= 200.0)),
    ):
        _add_runs(out, prefix, mask)

    for prefix, mask in (
        ("half", is_1_2), ("quarter", is_1_4), ("fast85", is_fast_85),
        ("sl_exit", prev_is_slider & active), ("c2c", (~is_slider) & (~prev_is_slider) & active),
    ):
        _add_cond(out, prefix, mask, dist, vel_head, vel_gap, cos_ang, valid_ang)

    _add_slider_features(out, objects, n_obj, gap, gap_beats, prev_is_slider)
    _add_density_layout_features(out, times, vel_act, dist_act, x_arr, y_arr)
    return out


def _variant_feature_dict(stats_by_mod):
    """Build the ordered {feature_name: value} dict from NM/HD/HR/DT variant rows."""
    stats_by_mod = stats_by_mod or {}
    nm = stats_by_mod.get("NM") or {}
    hd = stats_by_mod.get("HD") or {}
    hr = stats_by_mod.get("HR") or {}
    dt = stats_by_mod.get("DT") or {}

    def g(d, k):
        v = d.get(k)
        return float(v) if v is not None else 0.0

    nm_sr_raw, nm_pp_raw = g(nm, "star_rating"), g(nm, "pp")
    nm_sr, nm_pp = max(nm_sr_raw, 1e-2), max(nm_pp_raw, 1e-2)
    nm_aim, nm_spd, nm_acc = g(nm, "pp_aim"), g(nm, "pp_speed"), g(nm, "pp_acc")
    nm_len, nm_obj = max(g(nm, "length_seconds"), 1.0), max(g(nm, "object_count"), 1.0)
    hr_pp, dt_pp = max(g(hr, "pp"), 1e-2), max(g(dt, "pp"), 1e-2)
    hd_sr, hr_sr, dt_sr = g(hd, "star_rating"), g(hr, "star_rating"), g(dt, "star_rating")

    return {
        "nm_ar": g(nm, "ar"), "nm_od": g(nm, "od"), "nm_cs": g(nm, "circle_size"), "nm_sr": nm_sr_raw,
        "nm_bpm": g(nm, "bpm"), "nm_max_combo": g(nm, "max_combo"), "nm_len_s": g(nm, "length_seconds"),
        "nm_obj_cnt": g(nm, "object_count"), "nm_pp": nm_pp_raw, "nm_pp_aim": nm_aim,
        "nm_pp_spd": nm_spd, "nm_pp_acc": nm_acc,
        "nm_aim_pp_ratio": nm_aim / nm_pp, "nm_spd_pp_ratio": nm_spd / nm_pp, "nm_acc_pp_ratio": nm_acc / nm_pp,
        "nm_aim_spd_ratio": nm_aim / max(nm_spd, 1.0),
        "nm_log_aim_minus_spd": math.log1p(max(nm_aim, 0.0)) - math.log1p(max(nm_spd, 0.0)),
        # osu! pp scales roughly cubically with star rating; dividing by SR^3 makes skill-share comparisons SR-invariant.
        "nm_aim_per_sr3": nm_aim / (nm_sr**3), "nm_spd_per_sr3": nm_spd / (nm_sr**3), "nm_acc_per_sr3": nm_acc / (nm_sr**3),
        "nm_combo_per_obj": g(nm, "max_combo") / nm_obj, "nm_obj_per_s": g(nm, "object_count") / nm_len,
        "hd_sr": hd_sr, "hd_sr_diff": hd_sr - nm_sr_raw, "hd_sr_ratio": hd_sr / nm_sr, "hd_pp_ratio": g(hd, "pp") / nm_pp,
        "hr_sr": hr_sr, "hr_sr_diff": hr_sr - nm_sr_raw, "hr_sr_ratio": hr_sr / nm_sr,
        "hr_aim_pp_ratio": g(hr, "pp_aim") / hr_pp, "hr_spd_pp_ratio": g(hr, "pp_speed") / hr_pp,
        "hr_acc_pp_ratio": g(hr, "pp_acc") / hr_pp, "hr_nm_aim_ratio": g(hr, "pp_aim") / max(nm_aim, 1.0),
        "dt_sr": dt_sr, "dt_sr_diff": dt_sr - nm_sr_raw, "dt_sr_ratio": dt_sr / nm_sr,
        "dt_aim_pp_ratio": g(dt, "pp_aim") / dt_pp, "dt_spd_pp_ratio": g(dt, "pp_speed") / dt_pp,
        "dt_acc_pp_ratio": g(dt, "pp_acc") / dt_pp, "dt_nm_spd_ratio": g(dt, "pp_speed") / max(nm_spd, 1.0),
        "dt_nm_aim_ratio": g(dt, "pp_aim") / max(nm_aim, 1.0),
    }


def extract_osu_features(path):
    """Parse an osu!standard `.osu` file and return its `OSU_FEATURES` vector.

    Args:
        path (str | Path): Filesystem path to the `.osu` file.

    Returns:
        np.ndarray | None: 1-D `float32` array aligned with `OSU_FEATURES`, or
            `None` for non-standard modes, maps with fewer than 4 objects, or
            maps lacking an uninherited timing point.

    Raises:
        OSError: If the `.osu` file cannot be read.
    """
    parsed = _parse_osu_text(read_osu_text(path))
    if parsed is None:
        return None
    return _to_f32(_osu_feature_dict(parsed).values())


def extract_variant_features(stats_by_mod):
    """Build the `VARIANT_FEATURES` vector from per-mod difficulty/pp stats.

    Args:
        stats_by_mod (Mapping[str, Mapping[str, float | int | None]] | None):
            Mapping keyed by mod name in `STAT_MODS` (`"NM"`, `"HD"`, `"HR"`,
            `"DT"`) whose values provide the columns listed in `VARIANT_STATS`.
            Missing mods or `None` stat values default to `0.0`.

    Returns:
        np.ndarray: 1-D `float32` array aligned with `VARIANT_FEATURES`.
    """
    return _to_f32(_variant_feature_dict(stats_by_mod).values())


def extract_features(path, stats_by_mod):
    """Extract the full classifier feature vector for one beatmap.

    Args:
        path (str | Path): Filesystem path to the `.osu` file.
        stats_by_mod (Mapping[str, Mapping[str, float | int | None]] | None):
            Per-mod variant statistics for `STAT_MODS`.

    Returns:
        np.ndarray | None: 1-D `float32` array aligned with `FEATURE_NAMES`
            (`VARIANT_FEATURES + OSU_FEATURES`), or `None` if the `.osu` file
            is not a classifiable osu!standard beatmap.

    Raises:
        OSError: If the `.osu` file cannot be read.
    """
    osu_feats = extract_osu_features(path)
    if osu_feats is None:
        return None
    return np.concatenate([extract_variant_features(stats_by_mod), osu_feats])


def extract_osu_features_safe(path):
    """Multiprocessing-safe wrapper around `extract_osu_features`.

    Catches all exceptions so worker pools can report per-file failures without
    aborting a batch.

    Args:
        path (str | Path): Filesystem path to the `.osu` file.

    Returns:
        tuple[str, np.ndarray | str]: One of:
            - `("ok", vector)` with a `float32` `OSU_FEATURES` array,
            - `("skipped", reason)` when the map is non-standard or too short,
            - `("failed", error_message)` when reading or parsing raises.
    """
    try:
        vec = extract_osu_features(path)
    except Exception as exc:
        return "failed", f"{type(exc).__name__}: {exc}"
    if vec is None:
        return "skipped", "Not an osu!standard map with at least 4 objects and a timing point"
    return "ok", vec


# Derive canonical feature lists directly from the builders (single source of truth).
_MINIMAL_OSU = "[TimingPoints]\n0,500,4,2,0,50,1,0\n[HitObjects]\n" + "\n".join(
    f"{100 + 20 * i},100,{250 * i},1,0" for i in range(4)
)
_MINIMAL_PARSED = _parse_osu_text(_MINIMAL_OSU)
assert _MINIMAL_PARSED is not None
VARIANT_FEATURES = list(_variant_feature_dict({}).keys())
OSU_FEATURES = list(_osu_feature_dict(_MINIMAL_PARSED).keys())
FEATURE_NAMES = VARIANT_FEATURES + OSU_FEATURES
