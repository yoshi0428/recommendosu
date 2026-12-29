"""Tournament slot definitions, folder-based label scanner, and on-the-fly `.osu` stat helpers."""

from collections import defaultdict
from concurrent.futures import ProcessPoolExecutor, ThreadPoolExecutor
import multiprocessing
from pathlib import Path

from catalog.db_setup.beatmap_mods import build_variant_stats, calculate_variants_rosu
from catalog.db_setup.parser import parse_osu_bytes

# Tournament slot -> canonical mod variant, in canonical slot order.
TOURNAMENT_MODS = {
    **{f"nm{i}": "NM" for i in range(1, 9)},
    **{f"dt{i}": "DT" for i in range(1, 6)},
    **{f"hr{i}": "HR" for i in range(1, 5)},
    **{f"hd{i}": "HD" for i in range(1, 5)},
    **{f"fm{i}": "NM" for i in range(1, 5)},
    "tb": "NM",
    "dt2_and_dt3": "DT",
    "tiebreaker": "NM",
}

_SLOT_ORDER = tuple(TOURNAMENT_MODS)


def scan_slot_directory(osu_dir, *, keep_multicategory=True):
    """Scan `<osu_dir>/<SLOT>/*.osu` into `({beatmap_id: tuple_of_slots}, {beatmap_id: path_str})`."""
    root = Path(osu_dir).expanduser()
    if not root.exists():
        return {}, {}

    found = defaultdict(set)
    paths = {}
    osu_files = sorted(
        (p for p in root.rglob("*") if p.is_file() and p.suffix.lower() == ".osu"),
        key=str,
    )
    for path in osu_files:
        slot = path.parent.name.strip().lower()
        if slot not in TOURNAMENT_MODS:
            continue
        bid = path.stem
        found[bid].add(slot)
        paths.setdefault(bid, str(path))

    labels = {}
    kept_paths = {}
    for bid, slot_set in found.items():
        if not keep_multicategory and len(slot_set) >= 2:
            continue
        labels[bid] = tuple(slot for slot in _SLOT_ORDER if slot in slot_set)
        kept_paths[bid] = paths[bid]
    return labels, kept_paths


def scan_slot_labels(osu_dir, *, keep_multicategory=True):
    """Scan `<osu_dir>/<SLOT>/*.osu` and return `{beatmap_id: tuple_of_slots}`."""
    return scan_slot_directory(osu_dir, keep_multicategory=keep_multicategory)[0]


def _extract_osu_stats_worker(task):
    """Picklable worker computing base metadata and `rosu-pp-py` variant stats for one `.osu` file."""
    bid, path_str, mods_tuple = task
    try:
        raw_bytes = Path(path_str).read_bytes()
        bm_data = parse_osu_bytes(raw_bytes)
        if bm_data is None or not bm_data.get("object_count"):
            return None
        if bm_data["ar"] is None:
            bm_data["ar"] = bm_data["od"]
        mod_variants = {m: ([] if m == "NM" else [m]) for m in mods_tuple}
        calc = calculate_variants_rosu(raw_bytes, mod_variants, lazer=True)
        if not calc.get("ok"):
            return None
    except Exception:
        return None

    base_row = {
        "beatmap_id": str(bid),
        "slider_multiplier": bm_data.get("slider_multiplier"),
        "slider_tick": bm_data.get("slider_tick"),
    }
    variant_rows = []
    for mod in mods_tuple:
        mod_list, res = calc["variant_results"][mod]
        stats = build_variant_stats(bm_data, res, mod_list)
        variant_rows.append({"beatmap_id": str(bid), "mods": mod, **stats})
    return base_row, variant_rows


def extract_variant_stats_from_paths(paths_by_id, mods=("NM",), *, workers=None):
    """Compute `(beatmap_rows, variant_rows)` directly from `{beatmap_id: path}` using `rosu-pp-py`."""
    mods_tuple = tuple(mods)
    tasks = [(str(bid), str(path), mods_tuple) for bid, path in sorted(paths_by_id.items())]
    if not tasks:
        return [], []
    if workers == 1:
        results = list(map(_extract_osu_stats_worker, tasks))
    elif "fork" in multiprocessing.get_all_start_methods():
        ctx = multiprocessing.get_context("fork")
        with ProcessPoolExecutor(max_workers=workers, mp_context=ctx) as executor:
            results = list(executor.map(_extract_osu_stats_worker, tasks, chunksize=32))
    else:
        with ThreadPoolExecutor(max_workers=workers) as executor:
            results = list(executor.map(_extract_osu_stats_worker, tasks))
    beatmap_rows, variant_rows = [], []
    for item in results:
        if item is not None:
            beatmap_rows.append(item[0])
            variant_rows.extend(item[1])
    return beatmap_rows, variant_rows
