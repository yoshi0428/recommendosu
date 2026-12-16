"""Mod parsing, canonicalization, effective stat scaling, and osu-tools-py difficulty calculation."""

import math


def calculate_difficulty(file_path, mods, star_calculator):
    """Calculate osu!standard difficulty and pp attributes for a beatmap + mod combination.

    Args:
        file_path (str | Path): Local path to the `.osu` beatmap file.
        mods (Sequence[str]): Mod abbreviations passed to `osu-tools-py`
            (e.g. `[]`, `["HD"]`, `["HD", "DT"]`).
        star_calculator (VersionAwareOsuCalculator): Initialized osu! difficulty
            calculator.

    Returns:
        CalculationResult | None: Calculation result when `result.is_success`
            is `True`, otherwise `None`.
    """

    result = star_calculator.calculate(
        file_path=file_path,
        mode=0,
        mods=mods,
    )

    if not result.is_success:
        print(f"\nFAILED: {file_path}")
        print(f"Mods: {mods}")
        print(f"Error: {result.error}")
        return None

    return result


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
    """Compute effective osu!standard difficulty stat (`cs`, `hp`, `ar`, or `od`) under `mods`.

    `osu-tools-py` does not expose mod-adjusted CS/HP/AR/OD on its result
    object, so this implements osu!'s stat formulas directly: HR multiplies CS
    by 1.3 and HP/AR/OD by 1.4 (capped at 10), EZ halves all four, and DT/HT
    scale AR preempt and OD 300-hit windows by clock rate.

    Args:
        value (float | None): Base (NM) difficulty stat value.
        mods (Iterable[str]): Active mod abbreviations.
        stat (str): Lowercase stat key (`"cs"`, `"hp"`, `"ar"`, or `"od"`).

    Returns:
        float | None: Effective stat value, or `None` if `value` is `None`.
    """

    if value is None:
        return None

    mods = {mod.upper() for mod in mods}

    if stat in ("cs", "hp"):
        return _apply_cs_hp_mod(value, mods, stat)

    if stat in ("ar", "od"):
        return _apply_ar_od_mod(value, mods, stat)

    return value


def apply_bpm_mod(bpm, min_bpm, max_bpm, mods):
    """Scale base BPM triple by the mod clock rate (`1.5x` DT, `0.75x` HT, `1.0x` otherwise).

    Args:
        bpm (float | None): Base primary BPM.
        min_bpm (float | None): Base minimum BPM.
        max_bpm (float | None): Base maximum BPM.
        mods (Iterable[str]): Active mod abbreviations.

    Returns:
        tuple[float | None, float | None, float | None]: Effective
            `(bpm, min_bpm, max_bpm)`, preserving `None` inputs.
    """
    multiplier = _clock_rate(mods)

    return (
        bpm * multiplier if bpm is not None else None,
        min_bpm * multiplier if min_bpm is not None else None,
        max_bpm * multiplier if max_bpm is not None else None,
    )


def apply_length_mod(length_seconds, mods):
    """Scale beatmap play length by the inverse mod clock rate.

    Args:
        length_seconds (float | None): Base (NM) play duration in seconds.
        mods (Iterable[str]): Active mod abbreviations.

    Returns:
        float | None: Effective duration in seconds (`length / 1.5` for DT,
            `length / 0.75` for HT), or `None` if `length_seconds` is `None`.
    """
    if length_seconds is None:
        return None

    clock_rate = _clock_rate(mods)
    return length_seconds if math.isclose(clock_rate, 1.0) else length_seconds / clock_rate


def get_modded_stats(base_data, result, mods):
    """Combine mod-scaled base difficulty stats with `osu-tools-py` star/pp outputs.

    Args:
        base_data (Mapping[str, float | int | None]): Parsed base beatmap dict
            providing `hp_drain`, `circle_size`, `od`, and `ar`.
        result (CalculationResult): Output from `calculate_difficulty()`.
        mods (Iterable[str]): Active mod abbreviations.

    Returns:
        dict[str, float | int | None]: Effective `hp_drain`, `circle_size`, `od`,
            `ar`, `star_rating`, `max_combo`, `pp`, `pp_aim`, `pp_speed`,
            `pp_acc`, and `pp_flashlight`.
    """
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
    """Tokenize a concatenated or delimited osu! mod string into known mod codes.

    Args:
        mod_string (str): Mod specification such as `"HDDT"`, `"HD, HR"`,
            `"DT+FL"`, or `"NM"`.

    Returns:
        list[str]: Ordered list of uppercase mod abbreviations (`[]` for empty or `"NM"`).

    Raises:
        ValueError: If `mod_string` contains an unrecognized mod token.
    """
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
    """Normalize a mod string or collection into its canonical `MOD_ORDER` key.

    Deduplicates mods, maps empty/`None`/`"NM"` to `"NM"`, and normalizes `"NC"`
    to `"DT"`.

    Args:
        mods (str | Iterable[str] | None): Raw mod string or sequence/set of mods.

    Returns:
        str: Canonical concatenated mod key (e.g. `"NM"`, `"HDDT"`, `"HDHR"`).

    Raises:
        ValueError: If any mod token is unrecognized by `parse_mod_string()`.
    """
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
