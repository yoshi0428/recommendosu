"""Mod parsing, canonicalization, effective stat scaling, and `rosu-pp-py` difficulty calculation."""

from __future__ import annotations

from collections.abc import Mapping, Sequence
from dataclasses import dataclass
import math
from typing import Any

# Canonical 20 osu!standard mod combinations stored in the catalog DB.
# Keep in sync with Mods.MOD_COMBINATIONS in shared/.../Mods.java.
MOD_VARIANTS: dict[str, list[str]] = {
    "NM": [],
    "HD": ["HD"],
    "HR": ["HR"],
    "DT": ["DT"],
    "EZ": ["EZ"],
    "HT": ["HT"],
    "FL": ["FL"],
    "HDHR": ["HD", "HR"],
    "HDDT": ["HD", "DT"],
    "HDHRDT": ["HD", "HR", "DT"],
    "HRDT": ["HR", "DT"],
    "EZDT": ["EZ", "DT"],
    "EZHD": ["EZ", "HD"],
    "EZHT": ["EZ", "HT"],
    "HDHT": ["HD", "HT"],
    "HRHT": ["HR", "HT"],
    "HDHRFL": ["HD", "HR", "FL"],
    "HDFL": ["HD", "FL"],
    "HRFL": ["HR", "FL"],
    "DTFL": ["DT", "FL"],
}

NM_LABELS = ("NM1", "NM2", "NM3", "NM4", "NM5")


@dataclass
class SimpleCalcResult:
    """Picklable difficulty/PP result matching the fields expected by `get_modded_stats` / `insert_variant`."""

    stars: float
    max_combo: int | None
    pp: float | None
    pp_aim: float | None
    pp_speed: float | None
    pp_acc: float | None
    pp_flashlight: float | None


def _opt_float(val: Any) -> float | None:
    return float(val) if val is not None else None


def _opt_int(val: Any) -> int | None:
    return int(val) if val is not None else None


def calculate_variants_rosu(
    raw_bytes: bytes,
    mod_variants: Mapping[str, Sequence[str]] = MOD_VARIANTS,
    *,
    lazer: bool = True,
) -> dict[str, Any]:
    """Calculate osu!standard difficulty/PP variants in-memory using `rosu-pp-py` (`lazer=True`)."""
    import rosu_pp_py as rosu

    bm = rosu.Beatmap(bytes=raw_bytes)
    if bm.mode != rosu.GameMode.Osu:
        return {"ok": False, "reason": "non_standard_mode", "detail": f"rosu mode={bm.mode!r}"}
    if bm.is_suspicious():
        return {"ok": False, "reason": "suspicious_beatmap", "detail": "rosu-pp-py flagged beatmap as suspicious"}

    variant_results: dict[str, tuple[list[str], SimpleCalcResult]] = {}
    for vname, mods in mod_variants.items():
        perf = rosu.Performance(lazer=lazer) if vname == "NM" else rosu.Performance(mods=vname, lazer=lazer)
        res = perf.calculate(bm)
        variant_results[vname] = (
            list(mods),
            SimpleCalcResult(
                stars=float(res.difficulty.stars),
                max_combo=_opt_int(res.difficulty.max_combo),
                pp=_opt_float(res.pp),
                pp_aim=_opt_float(res.pp_aim),
                pp_speed=_opt_float(res.pp_speed),
                pp_acc=_opt_float(res.pp_accuracy),
                pp_flashlight=_opt_float(res.pp_flashlight),
            ),
        )
    return {"ok": True, "variant_results": variant_results}


def _clock_rate(mods):
    """Return the speed of the song with these mods: 1.5 for DT, 0.75 for HT, or 1.0."""
    mods = {mod.upper() for mod in mods}

    if "DT" in mods:
        return 1.5
    if "HT" in mods:
        return 0.75
    return 1.0


def _apply_cs_hp_mod(value, mods, stat):
    """Apply HR/EZ scaling to CS or HP."""
    if "HR" in mods:
        return min(10.0, value * (1.3 if stat == "cs" else 1.4))
    if "EZ" in mods:
        return value * 0.5
    return value


def _scale_ar_by_clock_rate(ar, clock_rate):
    """Scale AR preempt window by `clock_rate` and invert back to effective AR."""
    # osu! AR preempt window is piecewise-linear with a slope change at AR 5 (1200 ms).
    if ar <= 5.0:
        milliseconds = 1800.0 - 120.0 * ar
    else:
        milliseconds = 1200.0 - 150.0 * (ar - 5.0)

    milliseconds /= clock_rate

    if milliseconds >= 1200.0:
        return (1800.0 - milliseconds) / 120.0
    return 5.0 + (1200.0 - milliseconds) / 150.0


def _apply_ar_od_mod(value, mods, stat):
    """Apply HR/EZ and DT/HT clock-rate scaling to AR or OD."""
    result = value
    if "HR" in mods:
        result = min(10.0, result * 1.4)
    elif "EZ" in mods:
        result *= 0.5

    clock_rate = _clock_rate(mods)
    if math.isclose(clock_rate, 1.0):
        return result

    # DT/HT scale real-time windows rather than the nominal stat: convert to ms, divide by clock_rate, invert.
    if stat == "ar":
        result = _scale_ar_by_clock_rate(result, clock_rate)
    else:
        # osu! 300-judgement half-window: 79.5 - 6 * OD ms.
        milliseconds = (79.5 - 6.0 * result) / clock_rate
        result = (79.5 - milliseconds) / 6.0

    # osu! caps effective AR/OD at 11.0 under DT (AR/OD 10 at 1.5x speed), and 10.0 otherwise.
    max_value = 11.0 if "DT" in mods else 10.0
    return max(0.0, min(max_value, result))


def apply_mod_to_stat(value, mods, stat):
    """Compute effective osu!standard difficulty stat (`cs`, `hp`, `ar`, or `od`) under `mods`."""

    if value is None:
        return None

    mods = {mod.upper() for mod in mods}

    if stat in ("cs", "hp"):
        return _apply_cs_hp_mod(value, mods, stat)

    if stat in ("ar", "od"):
        return _apply_ar_od_mod(value, mods, stat)

    return value


def apply_bpm_mod(bpm, min_bpm, max_bpm, mods):
    """Scale base BPM triple by the mod clock rate (`1.5x` DT, `0.75x` HT, `1.0x` otherwise)."""
    multiplier = _clock_rate(mods)

    return (
        bpm * multiplier if bpm is not None else None,
        min_bpm * multiplier if min_bpm is not None else None,
        max_bpm * multiplier if max_bpm is not None else None,
    )


def apply_length_mod(length_seconds, mods):
    """Scale beatmap play length by the inverse mod clock rate."""
    if length_seconds is None:
        return None

    clock_rate = _clock_rate(mods)
    return length_seconds if math.isclose(clock_rate, 1.0) else length_seconds / clock_rate


def get_modded_stats(base_data, result, mods):
    """Combine mod-scaled base difficulty stats with `rosu-pp-py` star/pp outputs."""
    return {
        "hp_drain": apply_mod_to_stat(base_data["hp_drain"], mods, "hp"),
        "circle_size": apply_mod_to_stat(base_data["circle_size"], mods, "cs"),
        "od": apply_mod_to_stat(base_data["od"], mods, "od"),
        "ar": apply_mod_to_stat(base_data["ar"], mods, "ar"),
        "star_rating": result.stars,
        "max_combo": result.max_combo,
        "pp": result.pp,
        "pp_aim": result.pp_aim,
        "pp_speed": result.pp_speed,
        "pp_acc": result.pp_acc,
        "pp_flashlight": result.pp_flashlight,
    }


def build_variant_stats(base_data, difficulty_result, mods):
    """Compute the full effective `beatmap_variants` stat dict for one mod combination.

    Combines `get_modded_stats(...)`, clock-rate-scaled BPM triple, effective
    `length_seconds`, and `object_count`.
    """
    stats = get_modded_stats(base_data, difficulty_result, mods)
    bpm, min_bpm, max_bpm = apply_bpm_mod(
        base_data["bpm"], base_data["min_bpm"], base_data["max_bpm"], mods
    )
    return {
        **stats,
        "bpm": bpm,
        "min_bpm": min_bpm,
        "max_bpm": max_bpm,
        "length_seconds": apply_length_mod(base_data["length_seconds"], mods),
        "object_count": base_data["object_count"],
    }


MOD_ORDER = [
    "EZ", "NF", "HT", "HD", "HR", "DT", "NC", "FL",
    "DC", "SR", "NR",
    "SD", "PF", "FI", "TC", "CO", "BL", "ST", "AC",
    "AT", "CN", "RX", "AP", "SO",
    "TP", "DA", "CL", "RD", "DS", "MR", "AL", "SW", "SG", "IN", "CS", "HO",
    "1K", "2K", "3K", "4K", "5K", "6K", "7K", "8K", "9K", "10K",
    "TR", "WG", "SI", "GR", "DF", "WU", "WD", "BR", "AD", "FF", "MU", "NS",
    "MG", "RP", "AS", "FR", "BU", "MF", "SY", "DP", "BM",
    "TD", "SV2",
]
# Sort longest-first so greedy prefix matching recognizes 3-char mods (SV2, 10K) before 2-char prefixes.
KNOWN_MODS = sorted(MOD_ORDER, key=len, reverse=True)


def parse_mod_string(mod_string):
    """Tokenize a concatenated or delimited osu! mod string into known mod codes."""
    cleaned = str(mod_string).replace(",", "").replace(" ", "").replace("+", "").strip().upper()
    if not cleaned or cleaned == "NM":
        return []
    parsed = []
    pos = 0
    while pos < len(cleaned):
        for mod in KNOWN_MODS:
            if cleaned.startswith(mod, pos):
                parsed.append(mod)
                pos += len(mod)
                break
        else:
            raise ValueError(f"Unknown mod string: {mod_string!r}, remaining={cleaned[pos:]!r}")
    return parsed


def canonicalize_mods(mods):
    """Normalize a mod string or collection into its canonical `MOD_ORDER` key (collapsing `NC` -> `DT`)."""
    if mods is None:
        return "NM"
    if isinstance(mods, (list, tuple, set)):
        parsed = []
        for mod in mods:
            m = str(mod).strip().upper()
            if m and m != "NM":
                parsed.extend(parse_mod_string(m))
    else:
        m = str(mods).strip().upper()
        if not m or m == "NM":
            return "NM"
        parsed = parse_mod_string(m)
    unique = set(parsed)
    if not unique:
        return "NM"
    # Nightcore is gameplay- and difficulty-identical to DoubleTime; collapse NC -> DT to avoid duplicate variants.
    if "NC" in unique:
        unique.discard("NC")
        unique.add("DT")
    return "".join(sorted(unique, key=MOD_ORDER.index))
