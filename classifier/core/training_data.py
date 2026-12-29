"""Tournament slot definitions and folder-based label scanner for classifier training."""

from collections import defaultdict
from pathlib import Path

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
