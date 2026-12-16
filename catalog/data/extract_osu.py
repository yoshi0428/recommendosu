"""Extract `.osu` beatmap files from nested `.osz` archives into a flat output directory."""

import os
import zipfile
from pathlib import Path

from tqdm import tqdm

PROJECT_ROOT = Path(__file__).resolve().parents[0]
ROOT_DIR = PROJECT_ROOT / "nov2026/loved"
OUTPUT_DIR = PROJECT_ROOT / "check/loved"


def _unique_output_path(output_dir, filename):
    """Return a non-colliding path in `output_dir`, appending `_N` on collisions."""
    output_path = os.path.join(output_dir, filename)
    if not os.path.exists(output_path):
        return output_path

    # Append _N on filename collisions so identically named diffs
    # from separate .osz packs do not overwrite each other.
    base, extension = os.path.splitext(filename)
    counter = 1
    while True:
        output_path = os.path.join(output_dir, f"{base}_{counter}{extension}")
        if not os.path.exists(output_path):
            return output_path
        counter += 1


def _extract_archive(osz_path, output_dir):
    """Extract all `.osu` members from a single `.osz` archive and return the count."""
    extracted = 0
    try:
        with zipfile.ZipFile(osz_path, "r") as archive:
            for member in archive.infolist():
                if not member.filename.lower().endswith(".osu"):
                    continue

                filename = os.path.basename(member.filename)
                if not filename:
                    continue

                output_path = _unique_output_path(output_dir, filename)
                with (
                    archive.open(member) as source,
                    open(output_path, "wb") as target,
                ):
                    target.write(source.read())

                extracted += 1
    except zipfile.BadZipFile:
        print(f"\nInvalid .osz archive: {osz_path}")
    except (OSError, RuntimeError, ValueError, KeyError, zipfile.LargeZipFile) as e:
        print(f"\nFailed to extract {osz_path}: {e}")
    return extracted


def extract_osu_files(root_dir, output_dir):
    """Recursively scan `root_dir` for `.osz` archives and extract all `.osu` files.

    All extracted `.osu` files are placed directly into `output_dir`. When two
    archives contain identically named `.osu` files, an incremental `_N` suffix
    is appended to preserve both files.

    Args:
        root_dir (str | Path): Root directory searched recursively for `.osz` files.
        output_dir (str | Path): Flat destination directory (created if missing).

    Returns:
        None

    Raises:
        OSError: If `output_dir` cannot be created.
    """
    os.makedirs(output_dir, exist_ok=True)

    osz_files = [
        os.path.join(dirpath, filename)
        for dirpath, _, filenames in os.walk(root_dir)
        for filename in filenames
        if filename.lower().endswith(".osz")
    ]

    print(f"Found {len(osz_files)} .osz archives.")

    extracted_count = sum(
        _extract_archive(osz_path, output_dir)
        for osz_path in tqdm(osz_files, desc="Extracting .osu files")
    )

    print(f"\nExtracted {extracted_count} .osu files.")


if __name__ == "__main__":
    extract_osu_files(ROOT_DIR, OUTPUT_DIR)
