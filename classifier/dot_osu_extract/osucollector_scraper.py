"""
Scrape the tournament-slot collections that an osu!collector user uploaded, and sort their
beatmap IDs into one .txt file for each slot. Then downloader_backoff.py downloads the .osu
files of these lists.

    python -m classifier.dot_osu_extract.osucollector_scraper
    python -m classifier.dot_osu_extract.osucollector_scraper --user 18473778
    python -m classifier.dot_osu_extract.osucollector_scraper --collections 18935 18936

Output:

    dot_osu_extract/expanded_collection/{SLOT}.txt     the beatmap IDs in each slot (--ids-dir)
    dot_osu_extract/outputs/expanded_collection_cache/ (--work-dir, gitignored)
        json/{collection_id}.json  raw /api/collections/{id} response, reused unless --refresh
        manifest.csv               one row per (collection, beatmap): slot, skill, ids, checksum

A collection name such as "HR2 · Precision" splits into the slot "HR2" and the skill
"Precision". A beatmap in several collections is in the list of each slot.
"""

import argparse
import csv
import json
import re
import time
import urllib.error
import urllib.request
from pathlib import Path

COLLECTOR = "https://osucollector.com"
USER_AGENT = "recommendosu-collection-scraper/1.0"
HERE = Path(__file__).resolve().parent
DEFAULT_IDS_DIR = HERE / "expanded_collection"
DEFAULT_WORK_DIR = HERE / "outputs" / "expanded_collection_cache"
FIELDS = [
    "slot",
    "skill",
    "collection_id",
    "collection_name",
    "beatmap_id",
    "beatmapset_id",
    "checksum",
]


def _http_retry_wait(err, default_delay):
    """Return backoff wait seconds for retryable HTTP errors, or re-raise client errors."""
    if err.code != 429 and err.code < 500:
        raise err
    retry_after = err.headers.get("Retry-After")
    return float(retry_after) if retry_after and retry_after.isdigit() else default_delay


def http_get(url, retries=5):
    """Fetch `url` via HTTP GET with exponential backoff on 429, 5xx, and network errors.

    Args:
        url (str): Target URL to retrieve.
        retries (int): Maximum number of attempts before failing.

    Returns:
        bytes | None: Response body bytes, or `None` on HTTP 404.

    Raises:
        urllib.error.HTTPError: On non-404, non-429 4xx client errors.
        RuntimeError: If all retry attempts are exhausted.
    """
    delay = 2.0
    for attempt in range(retries):
        request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
        wait = delay
        try:
            with urllib.request.urlopen(request, timeout=30) as response:
                return response.read()
        except urllib.error.HTTPError as e:
            if e.code == 404:
                return None
            wait = _http_retry_wait(e, delay)
        except (urllib.error.URLError, TimeoutError, ConnectionError):
            wait = delay
        if attempt == retries - 1:
            raise RuntimeError(f"giving up on {url}")
        time.sleep(wait)
        delay *= 2
    raise RuntimeError(f"giving up on {url}")


def get_json(url, tries=8):
    """Fetch and decode JSON from `url`, retrying soft-rate-limited HTML responses.

    Under burst traffic, osu!collector occasionally returns HTTP 200 with an
    HTML error page instead of JSON; this helper backs off and retries.

    Args:
        url (str): API endpoint URL.
        tries (int): Maximum number of fetch/decode attempts.

    Returns:
        dict | list: Parsed JSON payload.

    Raises:
        RuntimeError: If valid JSON cannot be obtained within `tries` attempts.
        urllib.error.HTTPError: On unretryable 4xx responses from `http_get()`.
    """
    delay = 3.0
    for _ in range(tries):
        body = http_get(url)
        if body is not None:
            try:
                return json.loads(body)
            except ValueError:
                pass
        time.sleep(delay)
        delay = min(delay * 2, 120)
    raise RuntimeError(f"no JSON from {url}")


def user_collection_ids(user):
    """Scrape uploaded collection IDs from an osu!collector user profile page.

    Args:
        user (int | str): osu!collector user ID.

    Returns:
        list[int]: Sorted unique collection IDs linked on the user's uploads page.

    Raises:
        AttributeError: If the uploads page returns 404 (`http_get()` returns `None`).
        RuntimeError: If the HTTP request fails after retries.
    """
    html = http_get(f"{COLLECTOR}/users/{user}/uploads/collections").decode("utf-8", "replace")
    return sorted({int(m) for m in re.findall(r"/collections/(\d+)", html)})


def split_name(name):
    """Split a collection title like `'HR2 · Precision'` into `(slot, skill)`.

    Args:
        name (str): Raw osu!collector collection title.

    Returns:
        tuple[str, str]: `(slot, skill)` with whitespace removed from `slot`.
            When `'·'` is absent, `skill` is `""`.
    """
    slot, _, skill = name.partition("·")
    return slot.strip().replace(" ", ""), skill.strip()


def scrape(collection_ids, work_dir, refresh=False):
    """Fetch (or read cached) collection JSON and flatten into manifest rows.

    Args:
        collection_ids (Iterable[int]): osu!collector collection IDs to scrape.
        work_dir (Path): Working directory holding `json/{collection_id}.json` cache.
        refresh (bool): If `True`, ignore cached JSON files and re-fetch.

    Returns:
        list[dict[str, object]]: Manifest rows with keys matching `FIELDS`.

    Raises:
        RuntimeError: If fetching a collection fails.
        OSError: If cache files cannot be read or written.
    """
    json_dir = work_dir / "json"
    json_dir.mkdir(parents=True, exist_ok=True)
    rows = []
    for cid in collection_ids:
        path = json_dir / f"{cid}.json"
        if path.exists() and not refresh:
            collection = json.loads(path.read_text())
        else:
            collection = get_json(f"{COLLECTOR}/api/collections/{cid}")
            path.write_text(json.dumps(collection))
            # Throttle live API fetches to avoid osu!collector's soft rate limit
            # (HTTP 200 HTML error pages).
            time.sleep(1.0)
        slot, skill = split_name(collection["name"])
        before = len(rows)
        for beatmapset in collection["beatmapsets"]:
            for beatmap in beatmapset["beatmaps"]:
                rows.append({
                    "slot": slot,
                    "skill": skill,
                    "collection_id": cid,
                    "collection_name": collection["name"],
                    "beatmap_id": beatmap["id"],
                    "beatmapset_id": beatmapset["id"],
                    "checksum": beatmap.get("checksum") or "",
                })
        found = len(rows) - before
        expected = collection["beatmapCount"]
        note = "" if found == expected else f" (site says {expected})"
        print(f"  {cid} {collection['name']}: {found} beatmaps{note}")
    return rows


def write_outputs(rows, ids_dir, work_dir):
    """Write `manifest.csv` and per-slot `{SLOT}.txt` beatmap ID lists.

    Args:
        rows (Sequence[dict[str, object]]): Manifest rows returned by `scrape()`.
        ids_dir (Path): Directory for `{SLOT}.txt` files.
        work_dir (Path): Directory for `manifest.csv`.

    Returns:
        None

    Raises:
        OSError: If output files cannot be created, unlinked, or written.
    """
    with open(work_dir / "manifest.csv", "w", newline="", encoding="utf-8") as f:
        writer = csv.DictWriter(f, FIELDS)
        writer.writeheader()
        writer.writerows(rows)

    by_slot = {}
    for row in rows:
        by_slot.setdefault(row["slot"], set()).add(int(row["beatmap_id"]))
    ids_dir.mkdir(parents=True, exist_ok=True)
    # Remove stale .txt lists so renamed or removed slots do not linger in ids_dir.
    for old in ids_dir.glob("*.txt"):
        old.unlink()
    for slot, beatmap_ids in sorted(by_slot.items()):
        (ids_dir / f"{slot}.txt").write_text("".join(f"{b}\n" for b in sorted(beatmap_ids)))
    unique_count = len({r["beatmap_id"] for r in rows})
    print(
        f"{len(rows)} rows, {unique_count} unique beatmaps in {len(by_slot)} slots; "
        f"ID lists -> {ids_dir}, manifest -> {work_dir}"
    )


def main():
    """Parse CLI arguments, scrape osu!collector collections, and write slot ID lists.

    Returns:
        None

    Raises:
        RuntimeError: If scraping fails after retries.
        OSError: If output directories or files cannot be written.
    """
    parser = argparse.ArgumentParser(
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument(
        "--user",
        default="18473778",
        help="osu!collector user ID whose uploads to scrape",
    )
    parser.add_argument(
        "--collections",
        type=int,
        nargs="*",
        help="collection IDs instead of a user's uploads",
    )
    parser.add_argument(
        "--ids-dir",
        type=Path,
        default=DEFAULT_IDS_DIR,
        help="where the {SLOT}.txt lists go",
    )
    parser.add_argument(
        "--work-dir",
        type=Path,
        default=DEFAULT_WORK_DIR,
        help="collection JSON and manifest.csv",
    )
    parser.add_argument(
        "--refresh",
        action="store_true",
        help="re-fetch collection JSON already saved",
    )
    args = parser.parse_args()
    ids_dir, work_dir = args.ids_dir.expanduser(), args.work_dir.expanduser()
    work_dir.mkdir(parents=True, exist_ok=True)

    collection_ids = args.collections or user_collection_ids(args.user)
    print(f"{len(collection_ids)} collections")
    write_outputs(scrape(collection_ids, work_dir, args.refresh), ids_dir, work_dir)


if __name__ == "__main__":
    main()
