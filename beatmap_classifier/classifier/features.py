"""
Single-pass feature extraction for the tournament beatmap classifier.

Both training (train_classifier.py) and prediction (classifier/inference.py) call
extract_features(path, stats_by_mod), so there is no dataset-wide normalization
and no separate vector table that can drift between training and serving.
"""

import math
import re
from pathlib import Path

import numpy as np

# Mods read from beatmap_variants for cross-mod sensitivity features.
STAT_MODS = ("NM", "HD", "HR", "DT")

# Variant columns expected in each stats_by_mod[mod] mapping.
VARIANT_STATS = (
    "ar",
    "od",
    "circle_size",
    "star_rating",
    "bpm",
    "max_combo",
    "length_seconds",
    "object_count",
    "pp",
    "pp_aim",
    "pp_speed",
    "pp_acc",
)

# Musical beat subdivisions for rhythm-snap classification.
_SNAP_TARGETS = np.array([1.0, 0.5, 1.0 / 3.0, 0.25, 1.0 / 6.0, 0.125, 0.75, 1.5, 2.0], dtype=np.float64)
_SNAP_NAMES = ("1_1", "1_2", "1_3", "1_4", "1_6", "1_8", "3_4", "3_2", "2_1")

VARIANT_FEATURES = [
    # Core NM stats (non-duplicated)
    "nm_ar",
    "nm_od",
    "nm_cs",
    "nm_sr",
    "nm_bpm",
    "nm_max_combo",
    "nm_len_s",
    "nm_obj_cnt",
    "nm_pp",
    "nm_pp_aim",
    "nm_pp_spd",
    "nm_pp_acc",
    # Scale-invariant skill ratios
    "nm_aim_pp_ratio",
    "nm_spd_pp_ratio",
    "nm_acc_pp_ratio",
    "nm_aim_spd_ratio",
    "nm_log_aim_minus_spd",
    "nm_aim_per_sr3",
    "nm_spd_per_sr3",
    "nm_acc_per_sr3",
    "nm_combo_per_obj",
    "nm_obj_per_s",
    # Cross-mod sensitivity (HD / HR / DT vs NM)
    "hd_sr",
    "hd_sr_diff",
    "hd_sr_ratio",
    "hd_pp_ratio",
    "hr_sr",
    "hr_sr_diff",
    "hr_sr_ratio",
    "hr_aim_pp_ratio",
    "hr_spd_pp_ratio",
    "hr_acc_pp_ratio",
    "hr_nm_aim_ratio",
    "dt_sr",
    "dt_sr_diff",
    "dt_sr_ratio",
    "dt_aim_pp_ratio",
    "dt_spd_pp_ratio",
    "dt_acc_pp_ratio",
    "dt_nm_spd_ratio",
    "dt_nm_aim_ratio",
]


def _build_osu_feature_names():
    names = [
        # Map & timing metadata
        "slider_mult",
        "slider_tick_rate",
        "stack_leniency",
        "hp_drain",
        "n_uninherited",
        "n_inherited",
        "inherited_per_obj",
        "kiai_changes",
        "drain_s",
        "drain_ratio",
        "obj_per_drain_s",
        "nc_ratio",
        "spinner_ratio",
        # BPM & SV dynamics
        "bpm_mean",
        "bpm_std",
        "bpm_min",
        "bpm_max",
        "bpm_span",
        "bpm_chg_rate",
        "sv_mean",
        "sv_std",
        "sv_diff_mean",
        "sv_diff_max",
        "sv_chg_rate",
        # Effective fast / stream BPM & speed fractions
        "eff_bpm_fast_med",
        "eff_bpm_fast_p90",
        "eff_bpm_q_mean",
        "eff_bpm_q_p90",
        "fast110_frac",
        "fast85_frac",
        "fast72_frac",
        "fast62_frac",
    ]
    for prefix, qs in (
        ("dt", (5, 10, 25, 50, 75, 90)),
        ("gap", (10, 25, 50, 75, 90)),
        ("dist", (10, 25, 50, 75, 90, 95)),
        ("vel", (25, 50, 75, 90, 95)),
        ("vel_gap", (50, 75, 90, 95)),
    ):
        names += [f"{prefix}_mean", f"{prefix}_std"] + [f"{prefix}_p{q}" for q in qs]
    names += ["dvel_mean", "dvel_std", "dvel_p90", "dvel_p95", "ddt_mean", "ddt_std", "ddt_p90"]
    names += ["ang_mean", "ang_std"] + [f"ang_p{q}" for q in (10, 25, 50, 75, 90)]
    names += ["ang_flow", "ang_mid1", "ang_mid2", "ang_sharp"]
    names += [f"snap_{s}" for s in _SNAP_NAMES] + [
        "off_snap",
        "complex_rhythm",
        "snap_entropy",
        "rhythm_switch",
        "half_to_q",
        "q_to_half",
        "triplet_frac",
    ]
    for rp in ("q", "h", "f85", "f72", "sl", "cont"):
        names += [f"run_{rp}_{k}" for k in ("frac", "cnt_rate", "mean", "max", "p90", "ge4_rate", "ge8_rate", "ge15_frac")]
    for cp in ("half", "quarter", "fast85", "sl_exit", "c2c"):
        names += [
            f"cond_{cp}_{k}"
            for k in ("d_mean", "d_std", "d_p90", "v_mean", "v_p90", "vg_mean", "vg_p90", "cos_mean", "cos_std", "sharp_frac")
        ]
    names += [
        "sl_ratio",
        "sl_len_mean",
        "sl_len_std",
        "sl_len_p90",
        "sl_dur_mean",
        "sl_dur_std",
        "sl_dur_p10",
        "sl_dur_p90",
        "sl_buzz_frac",
        "sl_long_frac",
        "sl_rep_frac",
        "sl_rep_mean",
        "sl_rep_max",
        "sl_curv_mean",
        "sl_curv_std",
        "sl_curv_gt125",
        "sl_curv_gt200",
        "sl_ctrl_mean",
        "sl_ctrl_std",
        "sl_ctrl_ge4",
        "sl_type_B",
        "sl_type_P",
        "sl_type_L",
        "sl_sv_mean",
        "sl_sv_std",
        "sl_sv_iqr90_10",
        "sl_sv_max_min",
        "sl_tight_exit_beats",
        "sl_tight_exit_ms",
        "sl_exit_gap_med",
    ]
    names += [
        "dens1s_mean",
        "dens1s_std",
        "dens1s_p75",
        "dens1s_p90",
        "dens1s_p95",
        "dens1s_max",
        "dens4s_mean",
        "dens4s_std",
        "dens4s_p90",
        "dens4s_max",
        "dens1s_peak_ratio",
        "vwin_p95",
        "vwin_p50",
        "vwin_max",
        "vwin_peak_ratio",
        "dwin_p95",
        "dwin_p50",
        "dwin_peak_ratio",
        "x_std",
        "y_std",
        "edge_frac",
        "center_d_mean",
        "center_d_std",
        "stacked_frac",
        "big_jump_frac",
        "huge_jump_frac",
    ]
    return names


OSU_FEATURES = _build_osu_feature_names()
FEATURE_NAMES = VARIANT_FEATURES + OSU_FEATURES


def read_osu_text(path):
    """Return the decoded text of a .osu file (UTF-8, UTF-16, or latin-1)."""
    raw = Path(path).read_bytes()
    for encoding in ("utf-8-sig", "utf-16", "latin-1"):
        try:
            return raw.decode(encoding)
        except UnicodeError:
            continue
    return raw.decode("latin-1", "replace")


def beatmapset_id(path):
    """Return the BeatmapSetID of a .osu file so difficulties of one mapset stay in one fold."""
    match = re.search(r"^BeatmapSetID\s*:\s*(-?\d+)", read_osu_text(path), re.M)
    return match.group(1) if match and int(match.group(1)) > 0 else f"map-{Path(path).stem}"


def _quantiles(arr, qs):
    if len(arr) == 0:
        return [0.0] * len(qs)
    return [float(x) for x in np.percentile(arr, qs)]


def _run_stats(mask):
    """Summary statistics on contiguous True runs in a boolean array."""
    n = len(mask)
    if n == 0 or not mask.any():
        return [0.0] * 8
    padded = np.empty(n + 2, dtype=np.int8)
    padded[0] = 0
    padded[-1] = 0
    padded[1:-1] = mask.astype(np.int8)
    diffs = np.diff(padded)
    starts = np.flatnonzero(diffs == 1)
    ends = np.flatnonzero(diffs == -1)
    lens = (ends - starts).astype(np.float64)
    return [
        float(mask.mean()),
        float(len(lens)) / max(n, 1),
        float(lens.mean()),
        float(lens.max()),
        float(np.percentile(lens, 90)),
        float((lens >= 4).sum()) / max(n, 1),
        float((lens >= 8).sum()) / max(n, 1),
        float(lens[lens >= 15].sum()) / max(n, 1),
    ]


def extract_osu_features(path):
    """
    Parse an osu!standard .osu file in one pass and return its OSU_FEATURES
    float32 vector. Return None for non-standard modes, maps with fewer than 4
    objects, or maps with no uninherited timing point.
    """
    text = read_osu_text(path)
    section = None
    mode = 0
    slider_multiplier = 1.4
    slider_tick_rate = 1.0
    stack_leniency = 0.7
    hp_drain = 5.0
    timing = []
    objects = []
    n_uninherited = 0
    n_inherited = 0
    kiai_changes = 0
    prev_kiai = 0

    for line in text.splitlines():
        line = line.strip()
        if not line or line.startswith("//"):
            continue
        if line.startswith("[") and line.endswith("]"):
            section = line[1:-1]
            continue

        if section == "General":
            if line.startswith("Mode"):
                try:
                    mode = int(line.split(":", 1)[1])
                except ValueError:
                    pass
                if mode != 0:
                    return None
            elif line.startswith("StackLeniency"):
                try:
                    stack_leniency = float(line.split(":", 1)[1])
                except ValueError:
                    pass
        elif section == "Difficulty":
            if line.startswith("SliderMultiplier"):
                try:
                    slider_multiplier = float(line.split(":", 1)[1])
                except ValueError:
                    pass
            elif line.startswith("SliderTickRate"):
                try:
                    slider_tick_rate = float(line.split(":", 1)[1])
                except ValueError:
                    pass
            elif line.startswith("HPDrainRate"):
                try:
                    hp_drain = float(line.split(":", 1)[1])
                except ValueError:
                    pass
        elif section == "TimingPoints":
            parts = line.split(",")
            if len(parts) < 2:
                continue
            try:
                t, bl = float(parts[0]), float(parts[1])
            except ValueError:
                continue
            uninherited = len(parts) < 7 or parts[6].strip() == "1"
            kiai = 0
            if len(parts) >= 8:
                try:
                    kiai = int(float(parts[7])) & 1
                except ValueError:
                    kiai = 0
            if kiai != prev_kiai:
                kiai_changes += 1
                prev_kiai = kiai
            if uninherited and bl > 0:
                timing.append((t, bl, None))
                n_uninherited += 1
            elif bl < 0:
                sv = min(10.0, max(0.1, -100.0 / bl))
                timing.append((t, None, sv))
                n_inherited += 1
        elif section == "HitObjects":
            parts = line.split(",")
            if len(parts) < 4:
                continue
            try:
                x, y, t, kind = float(parts[0]), float(parts[1]), float(parts[2]), int(parts[3])
            except ValueError:
                continue
            o = {
                "x": x,
                "y": y,
                "t": t,
                "nc": 1.0 if (kind & 4) else 0.0,
                "kind": 0,
                "ex": x,
                "ey": y,
                "slides": 0,
                "length": 0.0,
                "end_t": t,
                "curve_type": "",
                "ctrl_pts": 0,
                "straight": 0.0,
            }
            if (kind & 2) and len(parts) >= 8:
                curve_str = parts[5]
                ctype = curve_str[0] if curve_str else "L"
                points = re.findall(r"(-?\d+(?:\.\d+)?):(-?\d+(?:\.\d+)?)", curve_str)
                last_x, last_y = (float(points[-1][0]), float(points[-1][1])) if points else (x, y)
                try:
                    slides = max(1, int(float(parts[6])))
                    length = max(0.0, float(parts[7]))
                except ValueError:
                    slides, length = 1, 0.0
                dx, dy = last_x - x, last_y - y
                straight = math.hypot(dx, dy)
                if straight > 0 and length > 0 and straight > length:
                    dx, dy = dx * length / straight, dy * length / straight
                o.update(
                    kind=1,
                    slides=slides,
                    length=length,
                    curve_type=ctype,
                    ctrl_pts=len(points),
                    straight=straight,
                )
                o["ex"], o["ey"] = (x + dx, y + dy) if slides % 2 == 1 else (x, y)
            elif kind & 8:
                o["kind"] = 2
                try:
                    o["end_t"] = float(parts[5])
                except (ValueError, IndexError):
                    pass
                o["ex"], o["ey"] = 256.0, 192.0
            objects.append(o)

    if mode != 0 or len(objects) < 4 or not any(bl for _, bl, _ in timing):
        return None

    objects.sort(key=lambda o: o["t"])
    timing.sort(key=lambda p: p[0])

    beat_length = next(bl for _, bl, _ in timing if bl)
    velocity = 1.0
    k = 0
    for o in objects:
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
        else:
            o["dur_beats"] = min(64.0, max(0.0, (o["end_t"] - o["t"]) / beat_length)) if o["kind"] == 2 else 0.0

    n_obj = len(objects)
    n_moves = n_obj - 1

    dist = np.empty(n_moves, np.float64)
    dt = np.empty(n_moves, np.float64)
    gap = np.empty(n_moves, np.float64)
    beats = np.empty(n_moves, np.float64)
    gap_beats = np.empty(n_moves, np.float64)
    bpm_arr = np.empty(n_moves, np.float64)
    sv_arr = np.empty(n_moves, np.float64)
    is_slider = np.empty(n_moves, np.bool_)
    prev_is_slider = np.empty(n_moves, np.bool_)
    is_spinner = np.empty(n_moves, np.bool_)
    nc_arr = np.empty(n_moves, np.float64)
    x_arr = np.empty(n_moves, np.float64)
    y_arr = np.empty(n_moves, np.float64)
    cos_ang = np.zeros(n_moves, np.float64)
    valid_ang = np.zeros(n_moves, np.bool_)

    prev_dx = prev_dy = prev_d = 0.0
    for i in range(1, n_obj):
        j = i - 1
        a, o = objects[i - 1], objects[i]
        cdx = o["x"] - a["ex"]
        cdy = o["y"] - a["ey"]
        cd = math.hypot(cdx, cdy)
        dist[j] = cd
        dt[j] = max(o["t"] - a["t"], 0.0)
        gap[j] = max(o["t"] - a["end_t"], 0.0)
        bl = max(o["bl"], 1.0)
        beats[j] = dt[j] / bl
        gap_beats[j] = gap[j] / bl
        bpm_arr[j] = min(60000.0 / bl, 600.0)
        sv_arr[j] = o["sv"]
        is_slider[j] = o["kind"] == 1
        prev_is_slider[j] = a["kind"] == 1
        is_spinner[j] = o["kind"] == 2
        nc_arr[j] = o["nc"]
        x_arr[j] = o["x"] / 512.0
        y_arr[j] = o["y"] / 384.0
        if j > 0 and cd > 1.0 and prev_d > 1.0:
            cos_ang[j] = max(-1.0, min(1.0, (prev_dx * cdx + prev_dy * cdy) / (cd * prev_d)))
            valid_ang[j] = True
        prev_dx, prev_dy, prev_d = cdx, cdy, cd

    times = np.array([o["t"] for o in objects], dtype=np.float64)
    active = dt < 2000.0
    dt_act = dt[active] if active.any() else dt
    gap_act = gap[active] if active.any() else gap
    dist_act = dist[active] if active.any() else dist
    beats_act = beats[active] if active.any() else beats

    vel_head = dist / np.maximum(dt, 10.0)
    vel_gap = dist / np.maximum(gap, 10.0)
    vel_act = vel_head[active] if active.any() else vel_head
    vel_gap_act = vel_gap[active] if active.any() else vel_gap
    dvel = np.abs(np.diff(vel_act)) if len(vel_act) > 1 else np.zeros(1)
    ddt = np.abs(np.diff(np.log1p(dt_act))) if len(dt_act) > 1 else np.zeros(1)

    # Beat-snap classification on active moves
    snap_dists = np.abs(beats_act[:, None] - _SNAP_TARGETS[None, :])
    nearest_idx = snap_dists.argmin(axis=1)
    nearest_err = snap_dists[np.arange(len(beats_act)), nearest_idx]
    on_snap = nearest_err < 0.045
    snap_fracs = [float((on_snap & (nearest_idx == s_idx)).mean()) for s_idx in range(len(_SNAP_TARGETS))]
    off_snap_frac = float((~on_snap).mean())
    complex_rhythm_frac = snap_fracs[2] + snap_fracs[4] + snap_fracs[6] + off_snap_frac
    snap_probs = np.array(snap_fracs + [off_snap_frac], dtype=np.float64)
    snap_probs = snap_probs[snap_probs > 0]
    snap_entropy = float(-(snap_probs * np.log2(snap_probs)).sum()) if len(snap_probs) else 0.0

    snap_id = np.where(on_snap, nearest_idx, len(_SNAP_TARGETS))
    rhythm_switch_rate = float((snap_id[1:] != snap_id[:-1]).mean()) if len(snap_id) > 1 else 0.0
    is_half_act = on_snap & (nearest_idx == 1)
    is_quarter_act = on_snap & (nearest_idx == 3)
    half_to_q = float((is_half_act[:-1] & is_quarter_act[1:]).mean()) if len(snap_id) > 1 else 0.0
    q_to_half = float((is_quarter_act[:-1] & is_half_act[1:]).mean()) if len(snap_id) > 1 else 0.0

    is_1_4 = np.abs(beats - 0.25) < 0.045
    is_1_2 = np.abs(beats - 0.50) < 0.045
    is_1_3 = (np.abs(beats - 1.0 / 3.0) < 0.04) | (np.abs(beats - 1.0 / 6.0) < 0.03)
    is_fast_110 = (dt > 1.0) & (dt <= 110.0)
    is_fast_85 = (dt > 1.0) & (dt <= 85.0)
    is_fast_72 = (dt > 1.0) & (dt <= 72.0)
    is_fast_62 = (dt > 1.0) & (dt <= 62.0)

    eff_bpm_all = np.zeros_like(dt)
    np.divide(15000.0, dt, out=eff_bpm_all, where=dt > 10.0)
    eff_bpm_fast = eff_bpm_all[is_fast_110]
    eff_bpm_q = bpm_arr[is_1_4]

    runs_q = _run_stats(is_1_4)
    runs_h = _run_stats(is_1_2)
    runs_f85 = _run_stats(is_fast_85)
    runs_f72 = _run_stats(is_fast_72)
    runs_sl = _run_stats(is_slider)
    runs_cont = _run_stats((dt > 1.0) & (dt <= 200.0))

    def _cond_stats(mask):
        if mask.sum() < 3:
            return [0.0] * 10
        d_m = dist[mask]
        v_m = vel_head[mask]
        vg_m = vel_gap[mask]
        a_mask = mask & valid_ang
        c_m = cos_ang[a_mask] if a_mask.sum() >= 2 else np.zeros(1)
        return [
            float(d_m.mean()),
            float(d_m.std()),
            float(np.percentile(d_m, 90)),
            float(v_m.mean()),
            float(np.percentile(v_m, 90)),
            float(vg_m.mean()),
            float(np.percentile(vg_m, 90)),
            float(c_m.mean()),
            float(c_m.std()),
            float((c_m < -0.25).mean()),
        ]

    cond_half = _cond_stats(is_1_2)
    cond_quarter = _cond_stats(is_1_4)
    cond_fast = _cond_stats(is_fast_85)
    cond_slider_exit = _cond_stats(prev_is_slider & active)
    cond_circle_to_circle = _cond_stats((~is_slider) & (~prev_is_slider) & active)

    cos_vals = cos_ang[valid_ang] if valid_ang.any() else np.zeros(1)
    ang_vals = np.arccos(cos_vals)
    ang_hist = [
        float((cos_vals > 0.7).mean()),
        float(((cos_vals > 0.0) & (cos_vals <= 0.7)).mean()),
        float(((cos_vals > -0.7) & (cos_vals <= 0.0)).mean()),
        float((cos_vals <= -0.7).mean()),
    ]

    sliders = [o for o in objects if o["kind"] == 1]
    n_sl = len(sliders)
    sl_ratio = n_sl / max(n_obj, 1)
    if n_sl > 0:
        sl_len = np.array([o["length"] for o in sliders], dtype=np.float64)
        sl_dur = np.array([o["dur_beats"] for o in sliders], dtype=np.float64)
        sl_rep = np.array([o["slides"] for o in sliders], dtype=np.float64)
        sl_str = np.array([o["straight"] for o in sliders], dtype=np.float64)
        sl_ctrl = np.array([o["ctrl_pts"] for o in sliders], dtype=np.float64)
        sl_sv = np.array([o["sv"] for o in sliders], dtype=np.float64)
        curv = np.ones_like(sl_len)
        np.divide(sl_len, sl_str, out=curv, where=sl_str > 5.0)
        curv = np.clip(curv, 1.0, 10.0)
        sl_feats = [
            sl_ratio,
            float(sl_len.mean()),
            float(sl_len.std()),
            float(np.percentile(sl_len, 90)),
            float(sl_dur.mean()),
            float(sl_dur.std()),
            float(np.percentile(sl_dur, 10)),
            float(np.percentile(sl_dur, 90)),
            float((sl_dur <= 0.26).mean()),
            float((sl_dur >= 0.95).mean()),
            float((sl_rep > 1).mean()),
            float(sl_rep.mean()),
            float(sl_rep.max()),
            float(curv.mean()),
            float(curv.std()),
            float((curv > 1.25).mean()),
            float((curv > 2.0).mean()),
            float(sl_ctrl.mean()),
            float(sl_ctrl.std()),
            float((sl_ctrl >= 4).mean()),
            float(sum(1 for o in sliders if o["curve_type"] == "B") / n_sl),
            float(sum(1 for o in sliders if o["curve_type"] == "P") / n_sl),
            float(sum(1 for o in sliders if o["curve_type"] == "L") / n_sl),
            float(sl_sv.mean()),
            float(sl_sv.std()),
            float(np.percentile(sl_sv, 90) - np.percentile(sl_sv, 10)),
            float(sl_sv.max() / max(sl_sv.min(), 0.1)),
            float((gap_beats[prev_is_slider] <= 0.26).mean()) if prev_is_slider.any() else 0.0,
            float((gap[prev_is_slider] <= 80.0).mean()) if prev_is_slider.any() else 0.0,
            float(np.median(gap_beats[prev_is_slider])) if prev_is_slider.any() else 0.0,
        ]
    else:
        sl_feats = [0.0] * 30

    sv_diffs = np.abs(np.diff(sv_arr)) if len(sv_arr) > 1 else np.zeros(1)
    sv_change_rate = float((sv_diffs > 0.05).mean())
    bpm_diffs = np.abs(np.diff(bpm_arr)) if len(bpm_arr) > 1 else np.zeros(1)
    bpm_change_rate = float((bpm_diffs > 1.0).mean())

    dens_1s = (np.searchsorted(times, times + 500.0) - np.searchsorted(times, times - 500.0)).astype(np.float64)
    dens_4s = (np.searchsorted(times, times + 2000.0) - np.searchsorted(times, times - 2000.0)).astype(np.float64) / 4.0
    if len(vel_act) >= 8:
        kernel = np.ones(8) / 8.0
        v_win = np.convolve(vel_act, kernel, mode="valid")
        d_win = np.convolve(dist_act, kernel, mode="valid")
        v_win_p95, v_win_p50, v_win_max = (
            float(np.percentile(v_win, 95)),
            float(np.percentile(v_win, 50)),
            float(v_win.max()),
        )
        d_win_p95, d_win_p50 = float(np.percentile(d_win, 95)), float(np.percentile(d_win, 50))
    else:
        v_win_p95 = v_win_p50 = v_win_max = d_win_p95 = d_win_p50 = 0.0

    x_std, y_std = float(x_arr.std()), float(y_arr.std())
    edge_frac = float(((x_arr < 0.15) | (x_arr > 0.85) | (y_arr < 0.15) | (y_arr > 0.85)).mean())
    center_dist = np.hypot(x_arr - 0.5, y_arr - 0.5)
    stacked_frac = float((dist_act < 10.0).mean())
    big_jump_frac = float((dist_act > 180.0).mean())
    huge_jump_frac = float((dist_act > 260.0).mean())

    drain_sec = float(dt_act.sum() / 1000.0)
    total_sec = float(max((times[-1] - times[0]) / 1000.0, 1.0)) if n_obj >= 2 else 1.0

    feats = [
        slider_multiplier,
        slider_tick_rate,
        stack_leniency,
        hp_drain,
        float(n_uninherited),
        float(n_inherited),
        float(n_inherited) / max(n_obj, 1),
        float(kiai_changes),
        drain_sec,
        drain_sec / total_sec,
        float(n_obj) / max(drain_sec, 1.0),
        float(nc_arr.mean()),
        float(is_spinner.mean()),
        float(bpm_arr.mean()),
        float(bpm_arr.std()),
        float(bpm_arr.min()),
        float(bpm_arr.max()),
        float(bpm_arr.max() - bpm_arr.min()),
        bpm_change_rate,
        float(sv_arr.mean()),
        float(sv_arr.std()),
        float(sv_diffs.mean()),
        float(sv_diffs.max()),
        sv_change_rate,
        float(np.median(eff_bpm_fast)) if len(eff_bpm_fast) else 0.0,
        float(np.percentile(eff_bpm_fast, 90)) if len(eff_bpm_fast) else 0.0,
        float(eff_bpm_q.mean()) if len(eff_bpm_q) else 0.0,
        float(np.percentile(eff_bpm_q, 90)) if len(eff_bpm_q) else 0.0,
        float(is_fast_110.mean()),
        float(is_fast_85.mean()),
        float(is_fast_72.mean()),
        float(is_fast_62.mean()),
        float(dt_act.mean()),
        float(dt_act.std()),
        *_quantiles(dt_act, (5, 10, 25, 50, 75, 90)),
        float(gap_act.mean()),
        float(gap_act.std()),
        *_quantiles(gap_act, (10, 25, 50, 75, 90)),
        float(dist_act.mean()),
        float(dist_act.std()),
        *_quantiles(dist_act, (10, 25, 50, 75, 90, 95)),
        float(vel_act.mean()),
        float(vel_act.std()),
        *_quantiles(vel_act, (25, 50, 75, 90, 95)),
        float(vel_gap_act.mean()),
        float(vel_gap_act.std()),
        *_quantiles(vel_gap_act, (50, 75, 90, 95)),
        float(dvel.mean()),
        float(dvel.std()),
        float(np.percentile(dvel, 90)),
        float(np.percentile(dvel, 95)),
        float(ddt.mean()),
        float(ddt.std()),
        float(np.percentile(ddt, 90)),
        float(ang_vals.mean()),
        float(ang_vals.std()),
        *_quantiles(ang_vals, (10, 25, 50, 75, 90)),
        *ang_hist,
        *snap_fracs,
        off_snap_frac,
        complex_rhythm_frac,
        snap_entropy,
        rhythm_switch_rate,
        half_to_q,
        q_to_half,
        float(is_1_3.mean()),
        *runs_q,
        *runs_h,
        *runs_f85,
        *runs_f72,
        *runs_sl,
        *runs_cont,
        *cond_half,
        *cond_quarter,
        *cond_fast,
        *cond_slider_exit,
        *cond_circle_to_circle,
        *sl_feats,
        float(dens_1s.mean()),
        float(dens_1s.std()),
        float(np.percentile(dens_1s, 75)),
        float(np.percentile(dens_1s, 90)),
        float(np.percentile(dens_1s, 95)),
        float(dens_1s.max()),
        float(dens_4s.mean()),
        float(dens_4s.std()),
        float(np.percentile(dens_4s, 90)),
        float(dens_4s.max()),
        float(np.percentile(dens_1s, 95) / max(np.percentile(dens_1s, 50), 1.0)),
        v_win_p95,
        v_win_p50,
        v_win_max,
        v_win_p95 / max(v_win_p50, 1e-4),
        d_win_p95,
        d_win_p50,
        d_win_p95 / max(d_win_p50, 1e-4),
        x_std,
        y_std,
        edge_frac,
        float(center_dist.mean()),
        float(center_dist.std()),
        stacked_frac,
        big_jump_frac,
        huge_jump_frac,
    ]
    arr = np.nan_to_num(np.array(feats, dtype=np.float64), nan=0.0, posinf=0.0, neginf=0.0)
    return np.clip(arr, -1e5, 1e5).astype(np.float32)


def extract_variant_features(stats_by_mod):
    """
    Build the VARIANT_FEATURES float32 vector from {mod: {stat: value}} for STAT_MODS.
    Missing mods or None values default to 0.
    """
    stats_by_mod = stats_by_mod or {}
    nm = stats_by_mod.get("NM") or {}
    hd = stats_by_mod.get("HD") or {}
    hr = stats_by_mod.get("HR") or {}
    dt = stats_by_mod.get("DT") or {}

    def g(d, k):
        v = d.get(k)
        return float(v) if v is not None else 0.0

    nm_sr_raw = g(nm, "star_rating")
    nm_sr = max(nm_sr_raw, 1e-2)
    nm_pp_raw = g(nm, "pp")
    nm_pp = max(nm_pp_raw, 1e-2)
    nm_aim = g(nm, "pp_aim")
    nm_spd = g(nm, "pp_speed")
    nm_acc = g(nm, "pp_acc")
    nm_len = max(g(nm, "length_seconds"), 1.0)
    nm_obj = max(g(nm, "object_count"), 1.0)
    hr_pp = max(g(hr, "pp"), 1e-2)
    dt_pp = max(g(dt, "pp"), 1e-2)

    hd_sr = g(hd, "star_rating")
    hr_sr = g(hr, "star_rating")
    dt_sr = g(dt, "star_rating")

    row = [
        g(nm, "ar"),
        g(nm, "od"),
        g(nm, "circle_size"),
        nm_sr_raw,
        g(nm, "bpm"),
        g(nm, "max_combo"),
        g(nm, "length_seconds"),
        g(nm, "object_count"),
        nm_pp_raw,
        nm_aim,
        nm_spd,
        nm_acc,
        nm_aim / nm_pp,
        nm_spd / nm_pp,
        nm_acc / nm_pp,
        nm_aim / max(nm_spd, 1.0),
        math.log1p(max(nm_aim, 0.0)) - math.log1p(max(nm_spd, 0.0)),
        nm_aim / (nm_sr**3),
        nm_spd / (nm_sr**3),
        nm_acc / (nm_sr**3),
        g(nm, "max_combo") / nm_obj,
        g(nm, "object_count") / nm_len,
        hd_sr,
        hd_sr - nm_sr_raw,
        hd_sr / nm_sr,
        g(hd, "pp") / nm_pp,
        hr_sr,
        hr_sr - nm_sr_raw,
        hr_sr / nm_sr,
        g(hr, "pp_aim") / hr_pp,
        g(hr, "pp_speed") / hr_pp,
        g(hr, "pp_acc") / hr_pp,
        g(hr, "pp_aim") / max(nm_aim, 1.0),
        dt_sr,
        dt_sr - nm_sr_raw,
        dt_sr / nm_sr,
        g(dt, "pp_aim") / dt_pp,
        g(dt, "pp_speed") / dt_pp,
        g(dt, "pp_acc") / dt_pp,
        g(dt, "pp_speed") / max(nm_spd, 1.0),
        g(dt, "pp_aim") / max(nm_aim, 1.0),
    ]
    arr = np.nan_to_num(np.array(row, dtype=np.float64), nan=0.0, posinf=0.0, neginf=0.0)
    return np.clip(arr, -1e5, 1e5).astype(np.float32)


def extract_features(path, stats_by_mod):
    """Return the combined FEATURE_NAMES float32 vector for one beatmap, or None if unparseable."""
    osu_feats = extract_osu_features(path)
    if osu_feats is None:
        return None
    return np.concatenate([extract_variant_features(stats_by_mod), osu_feats])


def extract_osu_features_safe(path):
    """
    Multiprocessing-safe wrapper around extract_osu_features(path).
    Return ("ok", vector), ("skipped", reason), or ("failed", error_message).
    """
    try:
        vec = extract_osu_features(path)
    except Exception as exc:
        return ("failed", f"{type(exc).__name__}: {exc}")
    if vec is None:
        return ("skipped", "Not an osu!standard map with at least 4 objects and a timing point")
    return ("ok", vec)
