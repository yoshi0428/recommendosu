"""
Find the real beatmap ID of each osu!standard .osu file before the database is filled.

The BeatmapID in a file is not always correct:

    - it is missing (old file formats)
    - BeatmapID:0 / -1 (for example, guest difficulties)
    - a real ID that several *different* files share (each difficulty of a
      set copies the ID of the Normal)

beatmap_id is the PRIMARY KEY, so an insert with such an ID makes the files
overwrite each other. For a problem file, the search uses this order:

    1. manual overrides  (fixed_beatmap_rows.csv, keyed by md5)
    2. seed database     (md5 -> beatmap_id of an existing database, read-only),
                         only if the seed ID is not the same bad or shared ID
    3. osu! API          /beatmaps/lookup?checksum=<md5>, cached in a JSON file

A file without an AR line (formats from before AR) also gets its AR from
these sources. If none has it, AR is the same as OD, as in osu!.

A file without a result is not inserted. It is logged.
"""

import csv
import hashlib
import json
import re
from collections import defaultdict
from pathlib import Path

from tqdm import tqdm

from catalog.db_setup.parser import decode_osu_bytes

BAD_IDS = {"0", "-1"}
# Legacy DB builds fell back to storing the 32-char MD5 hex digest as beatmap_id; never trust those as real IDs.
MD5_PATTERN = re.compile(r"^[0-9a-f]{32}$")

MODE_PATTERN = re.compile(r"^\s*Mode\s*:\s*(\d+)", re.M)
BEATMAP_ID_PATTERN = re.compile(r"^\s*BeatmapID\s*:\s*(-?\d+)", re.M)
BEATMAPSET_ID_PATTERN = re.compile(r"^\s*BeatmapSetID\s*:\s*(-?\d+)", re.M)
AR_PATTERN = re.compile(r"^\s*ApproachRate\s*:", re.M)

DEFAULT_OVERRIDES_PATH = Path(__file__).resolve().parent / "fixed_beatmap_rows.csv"

LOG_FIELDS = [
    "file",
    "md5",
    "file_beatmap_id",
    "problem",
    "source",
    "beatmap_id",
    "beatmapset_id",
    "outcome",
    "note",
]


def new_log_row(header, **fields):
    """Create a populate-log row dict initialized from a scanned file header.

    Args:
        header (Mapping[str, object]): Header dict returned by `read_osu_header()`.
        **fields: Optional `LOG_FIELDS` overrides (e.g. `problem`, `source`,
            `outcome`, `note`).

    Returns:
        dict[str, object]: Dict containing every key in `LOG_FIELDS` with `""`
            for unspecified columns.
    """
    row = dict.fromkeys(LOG_FIELDS, "")
    row.update(file=header["path"], md5=header["md5"], file_beatmap_id=header["file_beatmap_id"] or "")
    row.update(fields)
    return row


# ============================================================
# Scan
# ============================================================
def read_osu_header(path):
    """Extract MD5, mode, BeatmapID/BeatmapSetID, and AR presence without full parsing.

    Args:
        path (str | Path): Filesystem path to a `.osu` file.

    Returns:
        dict[str, object]: Dict with keys `"path"` (`str`), `"md5"` (`str`),
            `"mode"` (`int`, defaulting to `0`), `"file_beatmap_id"` (`str | None`),
            `"file_beatmapset_id"` (`str | None`), and `"has_ar"` (`bool`).

    Raises:
        OSError: If `path` cannot be read.
    """
    raw = Path(path).read_bytes()
    text = decode_osu_bytes(raw)

    def first(pattern):
        match = pattern.search(text)
        return match.group(1) if match else None

    return {
        "path": str(path),
        "md5": hashlib.md5(raw, usedforsecurity=False).hexdigest(),
        "mode": int(first(MODE_PATTERN) or 0),
        "file_beatmap_id": first(BEATMAP_ID_PATTERN),
        "file_beatmapset_id": first(BEATMAPSET_ID_PATTERN),
        "has_ar": AR_PATTERN.search(text) is not None,
    }


def scan_osu_files(root_dir):
    """Recursively scan all `.osu` files under `root_dir` in sorted path order.

    Args:
        root_dir (str | Path): Root directory containing `.osu` files.

    Returns:
        list[dict[str, object]]: Header dicts produced by `read_osu_header()`.

    Raises:
        OSError: If any discovered `.osu` file cannot be read.
    """
    paths = sorted(p for p in Path(root_dir).rglob("*") if p.suffix.lower() == ".osu")
    return [read_osu_header(p) for p in tqdm(paths, desc="Scanning .osu files")]


# ============================================================
# Sources
# ============================================================
def load_overrides(path):
    """Load manual beatmap ID/set/AR overrides from `fixed_beatmap_rows.csv`.

    Rows whose `old_beatmap_id` is a 32-char MD5 hex digest are keyed directly
    by that MD5 (overriding a bad or missing file ID). Rows with a numeric
    `old_beatmap_id` are keyed as `"id:<beatmap_id>"` to patch only
    `beatmapset_id` or `ar`.

    Args:
        path (str | Path | None): Path to the overrides CSV, or `None` to skip.

    Returns:
        dict[str, dict[str, str | float | None]]: Mapping from override key to
            `{"beatmap_id": str, "beatmapset_id": str | None, "ar": float | None}`.

    Raises:
        FileNotFoundError: If `path` is provided but does not exist.
        ValueError: If a non-empty `ar` cell cannot be parsed as `float`.
        KeyError: If required CSV columns are missing.
    """
    overrides = {}
    if path is None:
        return overrides
    if not Path(path).exists():
        raise FileNotFoundError(f"Overrides CSV not found: {path} (pass --overrides to point at it)")

    # utf-8-sig strips a leading UTF-8 BOM often added by Excel/Windows editors on the first column header.
    with open(path, newline="", encoding="utf-8-sig") as f:
        reader = csv.DictReader(f)
        reader.fieldnames = [field.strip() for field in (reader.fieldnames or [])]
        for row in reader:
            old_id = row["old_beatmap_id"].strip()
            key = old_id if MD5_PATTERN.match(old_id) else f"id:{old_id}"
            overrides[key] = {
                "beatmap_id": row["beatmap_id"].strip(),
                "beatmapset_id": row["beatmapset_id"].strip() or None,
                "ar": float(row["ar"]) if row["ar"].strip() else None,
            }

    return overrides


def load_seed(conn):
    """Load known MD5-to-beatmap mappings from an existing catalog database.

    Args:
        conn (sqlite3.Connection | None): Read-only SQLite connection to a seed
            catalog database, or `None` to return an empty mapping.

    Returns:
        dict[str, dict[str, object]]: Mapping from `md5` (`str`) to
            `{"beatmap_id": str, "beatmapset_id": str | None, "ar": float | None}`.

    Raises:
        sqlite3.OperationalError: If `conn` does not contain the `beatmaps` table.
    """
    if conn is None:
        return {}
    return {
        md5: {"beatmap_id": beatmap_id, "beatmapset_id": beatmapset_id, "ar": ar}
        for md5, beatmap_id, beatmapset_id, ar in conn.execute(
            "SELECT md5, beatmap_id, beatmapset_id, ar FROM beatmaps WHERE md5 IS NOT NULL"
        )
    }


class ChecksumLookup:
    """Disk-cached osu! API `/beatmaps/lookup?checksum=` resolver.

    Lazily constructs the API client on the first cache miss (so runs satisfied
    entirely by overrides, seed DB, or cached entries do not need `.env`
    credentials) and flushes the JSON cache after every miss. Previous `"error"`
    entries are retried on subsequent runs.
    """

    def __init__(self, cache_path, client_factory):
        """Initialize the lookup cache without authenticating to the osu! API yet.

        Args:
            cache_path (str | Path): JSON file path storing cached lookup results.
            client_factory (Callable[[], object]): Zero-arg factory returning an
                authenticated API client exposing `.get(endpoint, params=...)`.

        Raises:
            json.JSONDecodeError: If an existing cache file contains invalid JSON.
            OSError: If an existing cache file cannot be read.
        """
        self.cache_path = Path(cache_path)
        self.cache = json.loads(self.cache_path.read_text()) if self.cache_path.exists() else {}
        self.client_factory = client_factory
        self.client = None

    def __call__(self, md5):
        """Resolve a beatmap MD5 checksum via the on-disk cache or osu! API v2.

        Args:
            md5 (str): 32-character lowercase MD5 hex digest of a `.osu` file.

        Returns:
            dict[str, object]: Lookup dict with `"result"` in
                `{"found", "not_found", "error"}`. `"found"` entries include
                `"beatmap_id"`, `"beatmapset_id"`, `"mode"`, and `"ar"`;
                `"error"` entries include `"error"`.

        Raises:
            OSError: If writing the updated cache file to disk fails.
        """
        cached = self.cache.get(md5)
        if cached is not None and cached["result"] != "error":
            return cached

        from catalog.db_setup.osu_api import OsuAPINotFoundError

        # Defer client creation until an actual API miss so offline/fully-cached runs need no OAuth credentials.
        if self.client is None:
            self.client = self.client_factory()

        try:
            data = self.client.get("/beatmaps/lookup", params={"checksum": md5})
            result = {
                "result": "found",
                "beatmap_id": str(data["id"]),
                "beatmapset_id": str(data["beatmapset_id"]),
                "mode": data.get("mode"),
                "ar": data.get("ar"),
            }
        except OsuAPINotFoundError:
            result = {"result": "not_found"}
        except Exception as exc:
            result = {"result": "error", "error": f"{type(exc).__name__}: {exc}"}

        # Flush after every miss so interrupted bulk runs never lose paid API quota.
        self.cache[md5] = result
        self.cache_path.parent.mkdir(parents=True, exist_ok=True)
        self.cache_path.write_text(json.dumps(self.cache, indent=2, sort_keys=True))
        return result


# ============================================================
# ID search
# ============================================================
def _classify_id_problem(md5, file_id, md5s_by_file_id, overrides):
    """Return a human-readable problem description for a file's BeatmapID, or `None` if valid."""
    if file_id is None:
        return "no BeatmapID"
    if file_id in BAD_IDS:
        return f"BeatmapID:{file_id}"
    if len(md5s_by_file_id[file_id]) > 1:
        return f"BeatmapID shared by {len(md5s_by_file_id[file_id])} different files"
    # The manual overrides have priority over everything, also over a file ID
    # that looks valid (for example, an old file version with a BeatmapID
    # of a different map).
    if md5 in overrides and overrides[md5]["beatmap_id"] != file_id:
        return "file BeatmapID contradicted by override"
    return None


def _resolve_missing_ar(md5, overrides, seed, lookup):
    """Find a missing AR from the cheapest available source: override -> seed -> API."""
    ar = (overrides.get(md5) or {}).get("ar")
    if ar is not None:
        return ar, "override"
    ar = (seed.get(md5) or {}).get("ar")
    if ar is not None:
        return ar, "seed"
    api = lookup(md5)
    if api["result"] == "found":
        return api.get("ar"), "api"
    return None, ""


def _is_valid_seed_row(seed_row, file_id):
    return (
        seed_row is not None
        and seed_row["beatmap_id"] != file_id
        and seed_row["beatmap_id"] not in BAD_IDS
        and not MD5_PATTERN.match(seed_row["beatmap_id"])
    )


def _resolve_problem_entry(md5, file_id, row, overrides, seed, lookup, api_confirmed):
    """Resolve a beatmap with a missing/bad/shared ID via override -> seed -> API."""
    if md5 in overrides:
        row["source"] = "override"
        return overrides[md5]

    seed_row = seed.get(md5)
    if _is_valid_seed_row(seed_row, file_id):
        row["source"] = "seed"
        return seed_row

    api = lookup(md5)
    row["source"] = "api"
    if api["result"] == "found" and api["mode"] != "osu":
        row.update(outcome="skipped", note=f"API says mode={api['mode']}")
        return None
    if api["result"] != "found":
        row.update(
            outcome="skipped",
            note=api.get("error") or "checksum unknown to osu! (outdated or unsubmitted file)",
        )
        return None
    api_confirmed.add(md5)
    return api


def _resolve_missing_set_id(md5, beatmap_id, id_override, seed, lookup):
    """Resolve a missing or invalid BeatmapSetID via id-override -> seed -> API."""
    if id_override.get("beatmapset_id"):
        return id_override["beatmapset_id"], "override"

    seed_row = seed.get(md5) or {}
    if seed_row.get("beatmap_id") == beatmap_id and seed_row.get("beatmapset_id") not in (None, "", *BAD_IDS):
        return seed_row["beatmapset_id"], "seed"

    api = lookup(md5)
    if api["result"] == "found" and api["beatmap_id"] == beatmap_id:
        return api["beatmapset_id"], "api"
    return None, "unresolved"


def _backfill_set_ids(resolutions, first_by_md5, overrides, seed, lookup, log_rows):
    """Add BeatmapSetIDs (and AR) for files that had -1 or missing set IDs."""
    for md5, resolution in resolutions.items():
        id_override = overrides.get(f"id:{resolution['beatmap_id']}") or {}
        if resolution["ar"] is None and not first_by_md5[md5]["has_ar"]:
            resolution["ar"] = id_override.get("ar")

        if resolution["beatmapset_id"] not in (None, "", *BAD_IDS):
            continue

        set_id, source = _resolve_missing_set_id(md5, resolution["beatmap_id"], id_override, seed, lookup)
        resolution["beatmapset_id"] = set_id
        header = first_by_md5[md5]
        row = log_rows.setdefault(md5, new_log_row(header, source="file", beatmap_id=resolution["beatmap_id"]))
        row["problem"] = "; ".join(p for p in (row["problem"], "BeatmapSetID missing") if p)
        row["beatmapset_id"] = set_id or ""
        row["note"] = "; ".join(n for n in (row["note"], f"set ID from {source}") if n)


def _deduplicate_resolved_ids(resolutions, first_by_md5, api_confirmed, log_rows):
    """Ensure each resolved beatmap_id maps to at most one MD5."""
    md5s_by_resolved_id = defaultdict(list)
    for md5, resolution in resolutions.items():
        md5s_by_resolved_id[resolution["beatmap_id"]].append(md5)

    for beatmap_id, md5s in md5s_by_resolved_id.items():
        if len(md5s) == 1:
            continue

        def rank(candidate_md5, target_id=beatmap_id):
            return (
                candidate_md5 not in api_confirmed,
                first_by_md5[candidate_md5]["file_beatmap_id"] != target_id,
                first_by_md5[candidate_md5]["path"],
            )

        keep, *drop = sorted(md5s, key=rank)
        for md5 in drop:
            del resolutions[md5]
            header = first_by_md5[md5]
            row = log_rows.setdefault(md5, new_log_row(header, source="file", beatmap_id=beatmap_id))
            row.update(
                outcome="skipped",
                note=f"resolves to {beatmap_id}, already taken by {first_by_md5[keep]['path']}",
            )


def _index_headers(headers):
    """Deduplicate scanned headers by MD5 and group MD5s by their declared BeatmapID."""
    first_by_md5 = {}
    for header in headers:
        first_by_md5.setdefault(header["md5"], header)

    md5s_by_file_id = defaultdict(set)
    for header in first_by_md5.values():
        if header["file_beatmap_id"] is not None:
            md5s_by_file_id[header["file_beatmap_id"]].add(header["md5"])
    return first_by_md5, md5s_by_file_id


def _resolve_single_header(md5, header, md5s_by_file_id, overrides, seed, lookup, resolutions, log_rows, api_confirmed):
    """Resolve one unique-MD5 file header into `resolutions` and `log_rows`."""
    file_id = header["file_beatmap_id"]
    problem = _classify_id_problem(md5, file_id, md5s_by_file_id, overrides)

    if problem is None and header["has_ar"]:
        resolutions[md5] = {
            "beatmap_id": file_id,
            "beatmapset_id": header["file_beatmapset_id"],
            "ar": None,
        }
        return

    row = new_log_row(header, problem=problem or "no ApproachRate")
    log_rows[md5] = row

    # Only the AR is missing. Keep the ID of the file, and find the AR in the cheapest source.
    if problem is None:
        ar, source = _resolve_missing_ar(md5, overrides, seed, lookup)
        resolutions[md5] = {
            "beatmap_id": file_id,
            "beatmapset_id": header["file_beatmapset_id"],
            "ar": ar,
        }
        row.update(source=source or "OD fallback", beatmap_id=file_id, beatmapset_id=header["file_beatmapset_id"] or "")
        return

    resolved = _resolve_problem_entry(md5, file_id, row, overrides, seed, lookup, api_confirmed)
    if resolved is None:
        return

    resolutions[md5] = {
        "beatmap_id": resolved["beatmap_id"],
        "beatmapset_id": resolved["beatmapset_id"],
        "ar": None if header["has_ar"] else resolved.get("ar"),
    }
    row.update(beatmap_id=resolved["beatmap_id"], beatmapset_id=resolved["beatmapset_id"] or "")


def resolve_beatmap_ids(headers, lookup, overrides=None, seed=None):
    """Resolve canonical beatmap IDs, set IDs, and missing ARs for osu!standard files.

    Files with missing, bad (`0`/`-1`), or duplicate `BeatmapID` values are
    resolved in priority order: `overrides` -> `seed` -> `lookup` (osu! API).
    Any remaining duplicate resolved IDs are deduplicated so each `beatmap_id`
    maps to at most one MD5.

    Args:
        headers (Sequence[dict[str, object]]): Header dicts from `read_osu_header()`
            for osu!standard (`mode == 0`) files.
        lookup (Callable[[str], dict[str, object]]): Checksum resolver (typically
            a `ChecksumLookup` instance).
        overrides (Mapping[str, dict] | None): Optional manual overrides from
            `load_overrides()`.
        seed (Mapping[str, dict] | None): Optional seed DB map from `load_seed()`.

    Returns:
        tuple[dict[str, dict[str, object]], dict[str, dict[str, object]]]:
            - `resolutions`: `{md5: {"beatmap_id", "beatmapset_id", "ar"}}` for
              every insertable beatmap (`"ar"` is `None` unless the file omitted AR).
            - `log_rows`: `{md5: log_row_dict}` for every file that required
              resolution, patching, or rejection.
    """
    overrides = overrides or {}
    seed = seed or {}
    first_by_md5, md5s_by_file_id = _index_headers(headers)

    resolutions = {}
    log_rows = {}
    api_confirmed = set()

    for md5, header in tqdm(first_by_md5.items(), desc="Resolving beatmap IDs"):
        _resolve_single_header(
            md5, header, md5s_by_file_id, overrides, seed, lookup, resolutions, log_rows, api_confirmed
        )

    # Add the set IDs (and AR) that the file has as -1 or missing. Old files, and
    # some difficulties that were not submitted at export, have BeatmapSetID:-1
    # with a valid BeatmapID.
    _backfill_set_ids(resolutions, first_by_md5, overrides, seed, lookup, log_rows)

    # Two different files must never get the same ID. Prefer the file that the
    # API confirmed, then a file that had the ID itself, then the path order.
    _deduplicate_resolved_ids(resolutions, first_by_md5, api_confirmed, log_rows)

    return resolutions, log_rows


def write_log(log_rows, path):
    """Write beatmap ID resolution and insertion log rows to a CSV file.

    Rows are sorted deterministically by file path.

    Args:
        log_rows (Iterable[Mapping[str, object]]): Log row dicts conforming to
            `LOG_FIELDS`.
        path (str | Path): Output CSV path (parent directories created if needed).

    Returns:
        None

    Raises:
        OSError: If the log file cannot be created or written.
    """
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, "w", newline="", encoding="utf-8") as f:
        writer = csv.DictWriter(f, fieldnames=LOG_FIELDS)
        writer.writeheader()
        writer.writerows(sorted(log_rows, key=lambda r: r["file"]))
