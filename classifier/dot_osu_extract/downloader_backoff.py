"""
Download the `.osu` file of each beatmap ID in a list from osu.direct.
Waits between requests and backs off on rate limits, server errors, and
transient network failures.

    python downloader_backoff.py [input.txt | folder]
"""

import os
import random
import sys
import time
from pathlib import Path

import httpx

OUTPUTS = Path(__file__).resolve().parent / "outputs"
BASE_URL = "https://osu.direct/api/osu"
REQUEST_DELAY = 0.75
MAX_RETRIES = 8
INITIAL_BACKOFF = 5
MAX_BACKOFF = 300
TIMEOUT = 30

# Spoof a browser User-Agent so osu.direct's WAF/CDN does not block default httpx requests.
HEADERS = {
    "User-Agent": (
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
        "AppleWebKit/537.36 (KHTML, like Gecko) "
        "Chrome/151.0.0.0 Safari/537.36"
    )
}


def backoff_delay(retry_number):
    """Compute an exponential backoff wait with 0-25% jitter, capped at `MAX_BACKOFF`.

    Args:
        retry_number (int): Zero-based retry attempt index.

    Returns:
        float: Delay duration in seconds.
    """
    delay = min(INITIAL_BACKOFF * (2**retry_number), MAX_BACKOFF)
    return min(delay * random.uniform(1.0, 1.25), MAX_BACKOFF)


def get_retry_delay(response, retry_number):
    """Determine wait time after an HTTP 429 response.

    Honors a numeric `Retry-After` header (capped at `MAX_BACKOFF`) and falls
    back to `backoff_delay()` otherwise.

    Args:
        response (httpx.Response): HTTP 429 response object.
        retry_number (int): Zero-based retry attempt index.

    Returns:
        float: Delay duration in seconds.
    """
    try:
        return min(float(response.headers["Retry-After"]), MAX_BACKOFF)
    except (KeyError, ValueError):
        return backoff_delay(retry_number)


def download_file(session, beatmap_id, file_path):
    """Download one `.osu` file with retries on 429, 5xx, and network errors.

    Args:
        session (httpx.Client): Reusable HTTP client configured with `HEADERS`.
        beatmap_id (int | str): Numeric osu! beatmap ID to fetch.
        file_path (str | Path): Destination file path for the `.osu` bytes.

    Returns:
        bool: `True` if HTTP 200 was written to `file_path`, `False` otherwise.

    Raises:
        OSError: If writing the downloaded bytes to `file_path` fails.
    """

    url = f"{BASE_URL}/{beatmap_id}"

    for retry_number in range(MAX_RETRIES + 1):
        try:
            response = session.get(url, timeout=TIMEOUT)
        except httpx.HTTPError as e:
            if retry_number >= MAX_RETRIES:
                print(f"{beatmap_id}: request failed after {MAX_RETRIES} retries: {e}")
                return False

            delay = backoff_delay(retry_number)
            print(f"{beatmap_id}: network error: {e}")
            print(f"Retrying in {delay:.1f} seconds...")
            time.sleep(delay)
            continue

        if response.status_code == 200:
            with open(file_path, "wb") as outfile:
                outfile.write(response.content)
            return True

        if response.status_code == 429:
            if retry_number >= MAX_RETRIES:
                print(f"{beatmap_id}: still rate limited after {MAX_RETRIES} retries.")
                return False

            delay = get_retry_delay(response, retry_number)
            print(f"{beatmap_id}: HTTP 429 - rate limited.")
            print(f"Waiting {delay:.1f} seconds before retry...")
            time.sleep(delay)
            continue

        if response.status_code in (500, 502, 503, 504):
            if retry_number >= MAX_RETRIES:
                print(f"{beatmap_id}: server error {response.status_code} after retries.")
                return False

            delay = backoff_delay(retry_number)
            print(f"{beatmap_id}: HTTP {response.status_code}.")
            print(f"Retrying in {delay:.1f} seconds...")
            time.sleep(delay)
            continue

        print(f"Error downloading {beatmap_id}.osu: Status code {response.status_code}")
        return False

    return False


def download_beatmaps(input_file, output_folder):
    """Download every beatmap ID listed in `input_file` missing from `output_folder`.

    Args:
        input_file (str | Path): Text file containing one beatmap ID per line.
        output_folder (str | Path): Directory where `<beatmap_id>.osu` files are saved.

    Returns:
        None

    Raises:
        OSError: If `input_file` cannot be read or `output_folder` cannot be created/written.
    """
    os.makedirs(output_folder, exist_ok=True)

    with open(input_file, "r", encoding="utf-8") as infile:
        beatmap_ids = [line.strip() for line in infile if line.strip()]

    with httpx.Client(headers=HEADERS, follow_redirects=True) as session:
        total = len(beatmap_ids)
        for index, beatmap_id in enumerate(beatmap_ids, start=1):
            file_path = os.path.join(output_folder, f"{beatmap_id}.osu")

            if os.path.exists(file_path):
                print(f"[{index}/{total}] {beatmap_id}.osu already exists, skipping download")
                continue

            print(f"[{index}/{total}] Downloading {beatmap_id}.osu...")
            if download_file(session, beatmap_id, file_path):
                print(f"Downloaded {beatmap_id}.osu")

            if index < total:
                # Jitter inter-request pacing to avoid burst rate-limiting on osu.direct.
                time.sleep(REQUEST_DELAY * random.uniform(0.8, 1.2))


def output_folder(txt_file):
    """Map an ID list path to its namespaced output folder `outputs/<parent>/<stem>/`.

    Preserving the parent folder name keeps lists from different collections
    (e.g. `tournament/NM1.txt` vs `expanded_collection/NM1.txt`) isolated.

    Args:
        txt_file (str | Path): Path to a slot `.txt` file.

    Returns:
        Path: Destination directory path under `OUTPUTS`.
    """
    path = Path(txt_file).resolve()
    return OUTPUTS / path.parent.name / path.stem


if __name__ == "__main__":
    # No argument: all the .txt files in the current folder. A .txt file: that
    # list. A folder (for example expanded_collection): all the .txt files in it.
    if len(sys.argv) > 2:
        print("Usage: python downloader_backoff.py [input.txt | folder]")
        sys.exit(1)
    target = Path(sys.argv[1]) if len(sys.argv) == 2 else Path(".")
    txt_files = sorted(target.glob("*.txt")) if target.is_dir() else [target]
    for txt_file in txt_files:
        download_beatmaps(txt_file, output_folder(txt_file))
