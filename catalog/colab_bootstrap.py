"""Zero-dependency Google Colab bootstrap for recommendosu analysis notebooks.

When a notebook runs inside Google Colab, ``setup_notebook(name)`` installs any
missing Python wheels and downloads only the data files required by that
notebook from Google Drive.

By default, files are pulled selectively from the published ZIP archive via
HTTP ``Range`` requests (so ``catalog_analysis`` downloads ~199 MB instead of
the full 4.5 GB archive, and ``dataset_analysis`` streams only the contiguous
~1.1 GB ``expanded/`` span). Once standalone artifacts are uploaded to Google
Drive after the full ingest finishes, set their file IDs in
``DIRECT_DRIVE_IDS`` to download them directly instead.
"""

from __future__ import annotations

from dataclasses import dataclass
import importlib.util
from pathlib import Path
import struct
import subprocess
import sys
import urllib.request
import zipfile
import zlib

# Public Google Drive folder:
# https://drive.google.com/drive/folders/18nN9ndIKrnCCmfb1NyfjgoRwFgJCklU0
ARCHIVE_DRIVE_ID = "17wCW2r79eTjttRtsvonAgwxkBHmkW_rq"  # recommendosu-data_04-12-2026.zip
ARCHIVE_ROOT = "recommendosu-data"

# Optional overrides once standalone artifacts are uploaded to Google Drive.
# Populate any key with its Drive file ID to bypass ARCHIVE_DRIVE_ID.
DIRECT_DRIVE_IDS: dict[str, str | None] = {
    "recommender_db": None,
    "app_db": None,
    "classifier_data_zip": None,
}

_DRIVE_DOWNLOAD_URL = (
    "https://drive.usercontent.google.com/download?id={file_id}&export=download&confirm=t"
)
_CHUNK_SIZE = 1024 * 1024
_TAIL_READ_BYTES = 65536
_GAP_MERGE_BYTES = 2 * 1024 * 1024
_HTTP_TIMEOUT_S = 120
_UINT32_MAX = 0xFFFFFFFF
_SIG_EOCD = b"PK\x05\x06"
_SIG_ZIP64_LOC = b"PK\x06\x07"
_SIG_CD = b"PK\x01\x02"
_SIG_LOCAL = b"PK\x03\x04"
_METHOD_STORE = 0
_METHOD_DEFLATE = 8
_MB = 1_000_000


@dataclass(frozen=True)
class ZipEntry:
    """Minimal Central Directory metadata needed for Range extraction."""

    name: str
    method: int
    comp_size: int
    uncomp_size: int
    local_offset: int


def drive_download_url(file_id: str) -> str:
    """Build the direct Google Drive download URL for a public file ID."""
    return _DRIVE_DOWNLOAD_URL.format(file_id=file_id)


def _fetch_range(url: str, byte_range: str) -> tuple[bytes, int | None]:
    req = urllib.request.Request(url, headers={"Range": f"bytes={byte_range}"})
    with urllib.request.urlopen(req, timeout=_HTTP_TIMEOUT_S) as resp:
        cr = resp.headers.get("Content-Range")
        total = int(cr.split("/")[-1]) if cr and "/" in cr else None
        return resp.read(), total


def _resolve_zip64_extra(
    extra: bytes, uncomp_size: int, comp_size: int, local_offset: int
) -> tuple[int, int, int]:
    pos = 0
    while pos + 4 <= len(extra):
        hid, hlen = struct.unpack_from("<HH", extra, pos)
        if hid == 0x0001:
            fp = pos + 4
            if uncomp_size == _UINT32_MAX:
                uncomp_size = struct.unpack_from("<Q", extra, fp)[0]
                fp += 8
            if comp_size == _UINT32_MAX:
                comp_size = struct.unpack_from("<Q", extra, fp)[0]
                fp += 8
            if local_offset == _UINT32_MAX:
                local_offset = struct.unpack_from("<Q", extra, fp)[0]
            return uncomp_size, comp_size, local_offset
        pos += 4 + hlen
    return uncomp_size, comp_size, local_offset


def _locate_central_directory(url: str) -> tuple[int, int]:
    tail, total_size = _fetch_range(url, f"-{_TAIL_READ_BYTES}")
    eocd = tail.rfind(_SIG_EOCD)
    if eocd < 0:
        raise ValueError("Remote archive is missing ZIP End-of-Central-Directory record.")
    cd_size, cd_offset = struct.unpack_from("<II", tail, eocd + 12)
    if cd_size != _UINT32_MAX and cd_offset != _UINT32_MAX:
        return cd_offset, cd_size

    loc = tail.rfind(_SIG_ZIP64_LOC, 0, eocd)
    if loc < 0 or total_size is None:
        raise ValueError("Remote archive requires ZIP64 locator but none was found.")
    zip64_off = struct.unpack_from("<Q", tail, loc + 8)[0]
    rel = zip64_off - (total_size - len(tail))
    if rel >= 0 and rel + 56 <= len(tail):
        z64 = tail[rel : rel + 56]
    else:
        z64, _ = _fetch_range(url, f"{zip64_off}-{zip64_off + 55}")
    cd_size, cd_offset = struct.unpack_from("<QQ", z64, 40)
    return cd_offset, cd_size


def read_remote_zip_entries(url: str) -> list[ZipEntry]:
    """Fetch and parse a remote ZIP's Central Directory via HTTP Range."""
    cd_offset, cd_size = _locate_central_directory(url)
    cd, _ = _fetch_range(url, f"{cd_offset}-{cd_offset + cd_size - 1}")
    entries: list[ZipEntry] = []
    pos = 0
    while pos + 46 <= len(cd) and cd[pos : pos + 4] == _SIG_CD:
        method = struct.unpack_from("<H", cd, pos + 10)[0]
        comp_sz, uncomp_sz, name_len, extra_len, comment_len = struct.unpack_from(
            "<IIHHH", cd, pos + 20
        )
        local_off = struct.unpack_from("<I", cd, pos + 42)[0]
        name_end = pos + 46 + name_len
        name = cd[pos + 46 : name_end].decode("utf-8", errors="replace")
        if _UINT32_MAX in (comp_sz, uncomp_sz, local_off):
            extra = cd[name_end : name_end + extra_len]
            uncomp_sz, comp_sz, local_off = _resolve_zip64_extra(
                extra, uncomp_sz, comp_sz, local_off
            )
        entries.append(ZipEntry(name, method, comp_sz, uncomp_sz, local_off))
        pos = name_end + extra_len + comment_len
    return entries


def _safe_dest_path(base_dir: Path, rel_path: str) -> Path:
    dest = (base_dir / rel_path).resolve()
    root = base_dir.resolve()
    if dest != root and root not in dest.parents:
        raise ValueError(f"Refusing unsafe archive path: {rel_path!r}")
    return dest


def _read_exact(stream, size: int) -> bytes:
    buf = bytearray()
    while len(buf) < size:
        chunk = stream.read(size - len(buf))
        if not chunk:
            raise EOFError(f"Unexpected EOF after {len(buf)} of {size} bytes.")
        buf.extend(chunk)
    return bytes(buf)


def _discard_bytes(stream, count: int) -> None:
    remaining = count
    while remaining > 0:
        chunk = stream.read(min(_CHUNK_SIZE, remaining))
        if not chunk:
            raise EOFError(f"Unexpected EOF while skipping {remaining} bytes.")
        remaining -= len(chunk)


def _stream_entry_payload(stream, entry: ZipEntry, dest: Path) -> None:
    header = _read_exact(stream, 30)
    if header[:4] != _SIG_LOCAL:
        raise ValueError(f"Bad local ZIP header for {entry.name!r}")
    name_len, extra_len = struct.unpack_from("<HH", header, 26)
    _discard_bytes(stream, name_len + extra_len)

    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_suffix(dest.suffix + ".part")
    decompressor = zlib.decompressobj(-15) if entry.method == _METHOD_DEFLATE else None
    if entry.method not in (_METHOD_STORE, _METHOD_DEFLATE):
        raise ValueError(f"Unsupported ZIP compression method {entry.method} for {entry.name}")

    remaining = entry.comp_size
    try:
        with tmp.open("wb") as out:
            while remaining > 0:
                chunk = stream.read(min(_CHUNK_SIZE, remaining))
                if not chunk:
                    raise EOFError(f"Truncated payload for {entry.name!r}")
                remaining -= len(chunk)
                out.write(decompressor.decompress(chunk) if decompressor else chunk)
            if decompressor is not None:
                out.write(decompressor.flush())
        tmp.replace(dest)
    except Exception:
        tmp.unlink(missing_ok=True)
        raise


def extract_remote_zip_file(
    url: str, member_name: str, dest: Path, entries: list[ZipEntry] | None = None
) -> Path:
    """Download and decompress one member from a remote ZIP via HTTP Range."""
    catalog = entries if entries is not None else read_remote_zip_entries(url)
    entry = next((e for e in catalog if e.name == member_name), None)
    if entry is None:
        raise KeyError(f"Member {member_name!r} not found in remote archive.")

    # Extra 4 KB padding comfortably covers variable-length local filename/extra fields.
    end_byte = entry.local_offset + 30 + len(entry.name.encode("utf-8")) + 4096 + entry.comp_size
    req = urllib.request.Request(
        url, headers={"Range": f"bytes={entry.local_offset}-{end_byte}"}
    )
    print(
        f"Fetching {member_name} ({entry.comp_size / _MB:.1f} MB compressed "
        f"-> {entry.uncomp_size / _MB:.1f} MB)..."
    )
    with urllib.request.urlopen(req, timeout=_HTTP_TIMEOUT_S) as resp:
        _stream_entry_payload(resp, entry, dest)
    return dest


def _group_contiguous_entries(entries: list[ZipEntry]) -> list[list[ZipEntry]]:
    ordered = sorted(entries, key=lambda e: e.local_offset)
    groups: list[list[ZipEntry]] = []
    for entry in ordered:
        if not groups:
            groups.append([entry])
            continue
        prev = groups[-1][-1]
        prev_approx_end = prev.local_offset + 64 + len(prev.name) + prev.comp_size
        if entry.local_offset - prev_approx_end <= _GAP_MERGE_BYTES:
            groups[-1].append(entry)
        else:
            groups.append([entry])
    return groups


def extract_remote_zip_prefix(
    url: str, prefix: str, dest_dir: Path, entries: list[ZipEntry] | None = None
) -> int:
    """Stream-extract all files under ``prefix`` in minimal contiguous Range requests."""
    catalog = entries if entries is not None else read_remote_zip_entries(url)
    matched = [
        e for e in catalog if e.name.startswith(prefix) and not e.name.endswith("/")
    ]
    if not matched:
        raise KeyError(f"No members found under prefix {prefix!r}")

    total_comp = sum(e.comp_size for e in matched)
    groups = _group_contiguous_entries(matched)
    print(
        f"Streaming {len(matched):,} files under {prefix} "
        f"({total_comp / _MB:.1f} MB compressed across {len(groups)} HTTP range(s))..."
    )

    extracted = 0
    for group in groups:
        start = group[0].local_offset
        last = group[-1]
        end = last.local_offset + 30 + len(last.name.encode("utf-8")) + 4096 + last.comp_size
        req = urllib.request.Request(url, headers={"Range": f"bytes={start}-{end}"})
        with urllib.request.urlopen(req, timeout=_HTTP_TIMEOUT_S) as resp:
            cursor = start
            for entry in group:
                if entry.local_offset > cursor:
                    _discard_bytes(resp, entry.local_offset - cursor)
                    cursor = entry.local_offset
                rel = entry.name[len(prefix) :]
                target = _safe_dest_path(dest_dir, rel)
                header = _read_exact(resp, 30)
                if header[:4] != _SIG_LOCAL:
                    raise ValueError(f"Bad local ZIP header for {entry.name!r}")
                name_len, extra_len = struct.unpack_from("<HH", header, 26)
                _discard_bytes(resp, name_len + extra_len)
                _write_entry_data(resp, entry, target)
                cursor += 30 + name_len + extra_len + entry.comp_size
                extracted += 1
    return extracted


def _write_entry_data(stream, entry: ZipEntry, dest: Path) -> None:
    dest.parent.mkdir(parents=True, exist_ok=True)
    decompressor = zlib.decompressobj(-15) if entry.method == _METHOD_DEFLATE else None
    if entry.method not in (_METHOD_STORE, _METHOD_DEFLATE):
        raise ValueError(f"Unsupported ZIP compression method {entry.method} for {entry.name}")
    remaining = entry.comp_size
    with dest.open("wb") as out:
        while remaining > 0:
            chunk = stream.read(min(_CHUNK_SIZE, remaining))
            if not chunk:
                raise EOFError(f"Truncated payload for {entry.name!r}")
            remaining -= len(chunk)
            out.write(decompressor.decompress(chunk) if decompressor else chunk)
        if decompressor is not None:
            out.write(decompressor.flush())


def download_drive_file(file_id: str, dest: Path) -> Path:
    """Stream a standalone public Google Drive file directly to ``dest``."""
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_suffix(dest.suffix + ".part")
    url = drive_download_url(file_id)
    print(f"Downloading {dest.name} from Google Drive ({file_id})...")
    try:
        with urllib.request.urlopen(url, timeout=_HTTP_TIMEOUT_S) as resp, tmp.open("wb") as out:
            while chunk := resp.read(_CHUNK_SIZE):
                out.write(chunk)
        tmp.replace(dest)
    except Exception:
        tmp.unlink(missing_ok=True)
        raise
    return dest


def _ensure_packages(packages: tuple[tuple[str, str], ...]) -> None:
    missing = [pip_name for import_name, pip_name in packages if importlib.util.find_spec(import_name) is None]
    if missing:
        print(f"Installing missing packages: {', '.join(missing)}")
        subprocess.run([sys.executable, "-m", "pip", "install", "-q", *missing], check=True)


def _ensure_recommender_db(root: Path, archive_url: str) -> None:
    dest = root / "catalog" / "recommender.db"
    if dest.is_file() or (root / "catalog" / "recommender_next.db").is_file():
        return
    direct_id = DIRECT_DRIVE_IDS["recommender_db"]
    if direct_id:
        download_drive_file(direct_id, dest)
    else:
        extract_remote_zip_file(archive_url, f"{ARCHIVE_ROOT}/catalog/recommender.db", dest)


def _ensure_app_db(root: Path, archive_url: str) -> None:
    catalog_dir = root / "catalog"
    if any((catalog_dir / name).is_file() for name in ("app.public.db", "app.vps.db", "app.db")):
        return
    direct_id = DIRECT_DRIVE_IDS["app_db"]
    if direct_id:
        download_drive_file(direct_id, catalog_dir / "app.public.db")
    else:
        extract_remote_zip_file(archive_url, f"{ARCHIVE_ROOT}/catalog/app.db", catalog_dir / "app.db")


def _ensure_classifier_data(root: Path, archive_url: str, *, include_curated: bool) -> None:
    data_dir = root / "classifier" / "data"
    expanded_dir = data_dir / "expanded"
    if expanded_dir.is_dir() and any(expanded_dir.rglob("*.osu")):
        return
    direct_id = DIRECT_DRIVE_IDS["classifier_data_zip"]
    if direct_id:
        archive = download_drive_file(direct_id, data_dir / ".classifier_data.zip")
        try:
            with zipfile.ZipFile(archive) as zf:
                for info in zf.infolist():
                    if not info.is_dir():
                        target = _safe_dest_path(data_dir, info.filename)
                        target.parent.mkdir(parents=True, exist_ok=True)
                        target.write_bytes(zf.read(info))
        finally:
            archive.unlink(missing_ok=True)
        return

    if include_curated:
        extract_remote_zip_prefix(archive_url, f"{ARCHIVE_ROOT}/classifier/data/", data_dir)
    else:
        extract_remote_zip_prefix(
            archive_url, f"{ARCHIVE_ROOT}/classifier/data/expanded/", expanded_dir
        )


def setup_notebook(notebook_name: str, repo_root: Path | None = None) -> None:
    """Install missing dependencies and fetch required Drive data for a notebook."""
    root = (repo_root or Path.cwd()).resolve()
    archive_url = drive_download_url(ARCHIVE_DRIVE_ID)

    common_pkgs = (("polars", "polars"),)
    if notebook_name == "catalog_analysis":
        _ensure_packages(common_pkgs)
        _ensure_recommender_db(root, archive_url)
    elif notebook_name == "recommender_evaluation":
        _ensure_packages(common_pkgs)
        _ensure_app_db(root, archive_url)
    elif notebook_name == "dataset_analysis":
        _ensure_packages((*common_pkgs, ("rosu_pp_py", "rosu-pp-py")))
        _ensure_classifier_data(root, archive_url, include_curated=False)
    elif notebook_name == "model_evaluation":
        _ensure_packages((*common_pkgs, ("rosu_pp_py", "rosu-pp-py")))
        _ensure_classifier_data(root, archive_url, include_curated=True)
    else:
        raise ValueError(f"Unknown notebook_name: {notebook_name!r}")

    print(f"Colab bootstrap ready for {notebook_name}.")
