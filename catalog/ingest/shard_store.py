"""16-shard compressed SQLite storage for raw `.osu` files (`beatmap_id % num_shards`).

Uses standard `ROWID` (`beatmap_id INTEGER PRIMARY KEY`) with `PRAGMA page_size = 4096`
and `zstd` level 6 compression, which empirically keeps SQLite overhead at ~10.5%
(~8.16 KiB/file on disk; ~21 GB for 2.5M beatmaps) while supporting >10k random
verified reads/s and >27k sequential scans/s.
"""

from __future__ import annotations

import hashlib
import sqlite3
import time
from collections.abc import Iterable, Iterator
from dataclasses import dataclass
from pathlib import Path

from catalog.ingest.osu_codec import DEFAULT_ZSTD_LEVEL, compress_osu, decompress_osu

DEFAULT_NUM_SHARDS = 16
SHARD_PAGE_SIZE = 4096

_SHARD_SCHEMA = """
CREATE TABLE IF NOT EXISTS osu_files (
    beatmap_id  INTEGER PRIMARY KEY,
    md5         BLOB NOT NULL,
    raw_size    INTEGER NOT NULL,
    codec       INTEGER NOT NULL,
    fetched_at  REAL NOT NULL,
    source      TEXT NOT NULL,
    content     BLOB NOT NULL
);
"""


_UPSERT_SQL = """
INSERT INTO osu_files (beatmap_id, md5, raw_size, codec, fetched_at, source, content)
VALUES (?, ?, ?, ?, ?, ?, ?)
ON CONFLICT(beatmap_id) DO UPDATE SET
    md5 = excluded.md5,
    raw_size = excluded.raw_size,
    codec = excluded.codec,
    fetched_at = excluded.fetched_at,
    source = excluded.source,
    content = excluded.content
"""


def _decode_row(
    bid: int,
    md5_blob: bytes,
    raw_size: int,
    codec: int,
    fetched_at: float,
    source: str,
    content: bytes,
    verify_md5: bool,
) -> StoredOsuRecord:
    raw_bytes = decompress_osu(content, codec=codec)
    md5_hex = md5_blob.hex()
    if verify_md5:
        actual_md5 = hashlib.md5(raw_bytes, usedforsecurity=False).hexdigest()
        if actual_md5 != md5_hex:
            raise ValueError(
                f"Corrupt shard payload for beatmap {bid}: stored md5={md5_hex}, actual={actual_md5}"
            )
    return StoredOsuRecord(
        beatmap_id=int(bid),
        md5=md5_hex,
        raw_size=raw_size,
        fetched_at=fetched_at,
        source=source,
        raw_bytes=raw_bytes,
    )


@dataclass(frozen=True)
class StoredOsuRecord:
    """Decompressed `.osu` file retrieved from a shard."""

    beatmap_id: int
    md5: str
    raw_size: int
    fetched_at: float
    source: str
    raw_bytes: bytes


class OsuShardStore:
    """Manages `N` compressed SQLite shards holding exact raw `.osu` files keyed by `beatmap_id`."""

    def __init__(
        self,
        root_dir: str | Path,
        num_shards: int = DEFAULT_NUM_SHARDS,
        read_only: bool = False,
        zstd_level: int = DEFAULT_ZSTD_LEVEL,
    ):
        self.root_dir = Path(root_dir)
        self.num_shards = num_shards
        self.read_only = read_only
        self.zstd_level = zstd_level
        self._conns: dict[int, sqlite3.Connection] = {}
        if not read_only:
            self.root_dir.mkdir(parents=True, exist_ok=True)

    def shard_index(self, beatmap_id: int) -> int:
        return int(beatmap_id) % self.num_shards

    def shard_path(self, index: int) -> Path:
        return self.root_dir / f"osu_shard_{index:02d}.db"

    def _get_conn(self, index: int) -> sqlite3.Connection:
        conn = self._conns.get(index)
        if conn is not None:
            return conn

        path = self.shard_path(index)
        if self.read_only:
            conn = sqlite3.connect(f"file:{path}?mode=ro", uri=True)
        else:
            conn = sqlite3.connect(path)
            # page_size must be set before any tables exist on a fresh shard
            conn.execute(f"PRAGMA page_size = {SHARD_PAGE_SIZE}")
            conn.execute("PRAGMA journal_mode = WAL")
            conn.execute("PRAGMA synchronous = NORMAL")
            conn.execute("PRAGMA temp_store = MEMORY")
            conn.executescript(_SHARD_SCHEMA)
            conn.commit()
        self._conns[index] = conn
        return conn

    def put(
        self,
        beatmap_id: int,
        raw_bytes: bytes,
        source: str,
        *,
        expected_md5: str | None = None,
        fetched_at: float | None = None,
        commit: bool = True,
    ) -> str:
        """Compress and upsert one `.osu` file; returns its 32-char lowercase MD5 hex digest."""
        digest = hashlib.md5(raw_bytes, usedforsecurity=False).digest()
        md5_hex = digest.hex()
        if expected_md5 is not None and md5_hex != expected_md5.lower():
            raise ValueError(f"MD5 mismatch for beatmap {beatmap_id}: expected {expected_md5}, got {md5_hex}")

        codec, compressed = compress_osu(raw_bytes, level=self.zstd_level)
        ts = time.time() if fetched_at is None else fetched_at
        conn = self._get_conn(self.shard_index(beatmap_id))
        conn.execute(_UPSERT_SQL, (int(beatmap_id), digest, len(raw_bytes), codec, ts, source, compressed))
        if commit:
            conn.commit()
        return md5_hex

    def put_many(self, items: Iterable[tuple[int, bytes, str]], fetched_at: float | None = None) -> dict[int, str]:
        """Batch-compress and upsert `(beatmap_id, raw_bytes, source)` tuples across shards."""
        ts = time.time() if fetched_at is None else fetched_at
        by_shard: dict[int, list[tuple]] = {}
        md5_by_id: dict[int, str] = {}
        for beatmap_id, raw_bytes, source in items:
            bid = int(beatmap_id)
            digest = hashlib.md5(raw_bytes, usedforsecurity=False).digest()
            md5_by_id[bid] = digest.hex()
            codec, compressed = compress_osu(raw_bytes, level=self.zstd_level)
            by_shard.setdefault(self.shard_index(bid), []).append(
                (bid, digest, len(raw_bytes), codec, ts, source, compressed)
            )
        for shard_idx, rows in by_shard.items():
            conn = self._get_conn(shard_idx)
            conn.executemany(_UPSERT_SQL, rows)
            conn.commit()
        return md5_by_id

    def get(self, beatmap_id: int, verify_md5: bool = True) -> StoredOsuRecord | None:
        """Retrieve and decompress one `.osu` file by `beatmap_id`, optionally verifying its MD5."""
        idx = self.shard_index(beatmap_id)
        if self.read_only and not self.shard_path(idx).exists():
            return None
        conn = self._get_conn(idx)
        row = conn.execute(
            "SELECT md5, raw_size, codec, fetched_at, source, content FROM osu_files WHERE beatmap_id = ?",
            (int(beatmap_id),),
        ).fetchone()
        if row is None:
            return None
        return _decode_row(int(beatmap_id), *row, verify_md5=verify_md5)

    def delete(self, beatmap_id: int, commit: bool = True) -> bool:
        """Delete a beatmap from its shard if present."""
        conn = self._get_conn(self.shard_index(beatmap_id))
        cur = conn.execute("DELETE FROM osu_files WHERE beatmap_id = ?", (int(beatmap_id),))
        if commit:
            conn.commit()
        return cur.rowcount > 0

    def iter_all(self, verify_md5: bool = False) -> Iterator[StoredOsuRecord]:
        """Sequentially stream every stored `.osu` file across all existing shards."""
        for idx in range(self.num_shards):
            if not self.shard_path(idx).exists():
                continue
            conn = self._get_conn(idx)
            for row in conn.execute(
                "SELECT beatmap_id, md5, raw_size, codec, fetched_at, source, content FROM osu_files"
            ):
                yield _decode_row(*row, verify_md5=verify_md5)

    def stats(self) -> dict[str, int]:
        """Return total stored file count, raw bytes, and on-disk SQLite shard bytes."""
        count = 0
        raw_bytes = 0
        disk_bytes = 0
        for idx in range(self.num_shards):
            p = self.shard_path(idx)
            if not p.exists():
                continue
            disk_bytes += p.stat().st_size
            conn = self._get_conn(idx)
            c, r = conn.execute("SELECT COUNT(*), COALESCE(SUM(raw_size), 0) FROM osu_files").fetchone()
            count += c
            raw_bytes += r
        return {"count": count, "raw_bytes": raw_bytes, "disk_bytes": disk_bytes}

    def commit_all(self) -> None:
        for conn in self._conns.values():
            if conn.in_transaction:
                conn.commit()

    def checkpoint_all(self) -> None:
        """Flush WAL files cleanly into main shard DB files."""
        if self.read_only:
            return
        for conn in self._conns.values():
            conn.commit()
            conn.execute("PRAGMA wal_checkpoint(TRUNCATE)")

    def close(self) -> None:
        for conn in self._conns.values():
            try:
                if not self.read_only:
                    conn.commit()
            finally:
                conn.close()
        self._conns.clear()

    def __enter__(self) -> "OsuShardStore":
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self.close()
