"""Download `.osu` beatmap files listed in slot `.txt` files from osu.direct with backoff.

    python -m classifier.dot_osu_extract.downloader_backoff [input.txt | folder]
"""

import argparse
import os
import random
import time
from pathlib import Path

import requests

from catalog.ingest.fetcher import MIRROR_UA, _parse_retry_after_delay

OUTPUTS = Path(__file__).resolve().parent / "outputs"
BASE_URL = "https://osu.direct/api/osu"
REQUEST_DELAY = 0.75
MAX_RETRIES = 8
INITIAL_BACKOFF = 5
MAX_BACKOFF = 300
TIMEOUT = 30
HEADERS = {"User-Agent": MIRROR_UA}


def backoff_delay(retry_number):
    """Return exponential backoff delay with 0-25% jitter, capped at `MAX_BACKOFF`."""
    delay = min(INITIAL_BACKOFF * (2**retry_number), MAX_BACKOFF)
    return min(delay * random.uniform(1.0, 1.25), MAX_BACKOFF)


def get_retry_delay(headers, retry_number):
    """Honor `Retry-After` on HTTP 429, falling back to `backoff_delay()`."""
    lower = {k.lower(): v for k, v in (headers or {}).items()}
    return _parse_retry_after_delay(lower, backoff_delay(retry_number), max_delay=MAX_BACKOFF)


def _fetch_once(url):
    """Perform one HTTP GET via `requests` and return `(status_code, headers, body)`."""
    resp = requests.get(url, headers=HEADERS, timeout=TIMEOUT)
    return int(resp.status_code), resp.headers, resp.content


def _write_atomic(file_path, content):
    dest = Path(file_path)
    tmp_path = dest.with_name(f"{dest.name}.tmp")
    tmp_path.write_bytes(content)
    os.replace(tmp_path, dest)


def _retry_delay_for_status(status_code, resp_headers, content, retry_number):
    """Return `(outcome, message, delay)` where `outcome` is `'ok'`, `'retry'`, or `'fatal'`."""
    if status_code == 200 and content:
        return "ok", "", 0.0
    if status_code == 200:
        return "retry", "empty HTTP 200 body", backoff_delay(retry_number)
    if status_code == 429:
        return "retry", "HTTP 429 - rate limited", get_retry_delay(resp_headers, retry_number)
    if status_code >= 500:
        return "retry", f"HTTP {status_code}", backoff_delay(retry_number)
    return "fatal", f"Status code {status_code}", 0.0


def download_file(beatmap_id, file_path, fetch_fn=_fetch_once):
    """Download one `.osu` file with retries on 429, 5xx, empty 200, and network errors."""
    url = f"{BASE_URL}/{beatmap_id}"
    for retry_number in range(MAX_RETRIES + 1):
        try:
            status_code, resp_headers, content = fetch_fn(url)
        except OSError as exc:
            reason, delay = f"network error: {exc}", backoff_delay(retry_number)
        else:
            outcome, reason, delay = _retry_delay_for_status(status_code, resp_headers, content, retry_number)
            if outcome == "ok":
                _write_atomic(file_path, content)
                return True
            if outcome == "fatal":
                print(f"Error downloading {beatmap_id}.osu: {reason}")
                return False

        if retry_number >= MAX_RETRIES:
            print(f"{beatmap_id}: failed after {MAX_RETRIES} retries ({reason})")
            return False
        print(f"{beatmap_id}: {reason}; retrying in {delay:.1f}s...")
        time.sleep(delay)
    return False


def download_beatmaps(input_file, output_dir):
    """Download every beatmap ID listed in `input_file` missing from `output_dir`."""
    os.makedirs(output_dir, exist_ok=True)
    with open(input_file, "r", encoding="utf-8") as infile:
        beatmap_ids = [line.strip() for line in infile if line.strip()]

    total = len(beatmap_ids)
    for index, beatmap_id in enumerate(beatmap_ids, start=1):
        file_path = os.path.join(output_dir, f"{beatmap_id}.osu")
        if os.path.exists(file_path):
            print(f"[{index}/{total}] {beatmap_id}.osu already exists, skipping download")
            continue
        print(f"[{index}/{total}] Downloading {beatmap_id}.osu...")
        if download_file(beatmap_id, file_path):
            print(f"Downloaded {beatmap_id}.osu")
        if index < total:
            time.sleep(REQUEST_DELAY * random.uniform(0.8, 1.2))


def output_folder(txt_path):
    """Map an ID list path to its namespaced output folder `outputs/<parent>/<stem>/`."""
    path = Path(txt_path).resolve()
    return OUTPUTS / path.parent.name / path.stem


def main(argv=None):
    parser = argparse.ArgumentParser(description="Download .osu files listed in .txt files from osu.direct.")
    parser.add_argument("target", nargs="?", type=Path, default=Path("."), help="Path to a .txt ID list or folder.")
    args = parser.parse_args(argv)
    txt_files = sorted(args.target.glob("*.txt")) if args.target.is_dir() else [args.target]
    for txt_file in txt_files:
        download_beatmaps(txt_file, output_folder(txt_file))


if __name__ == "__main__":
    main()
