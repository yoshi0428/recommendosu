"""Compression helper for SQLite `.osu` shards.

Prefers standard RFC 8878 Zstandard frames (`CODEC_ZSTD = 1`) via Python 3.14+
stdlib `compression.zstd` or the `zstandard` package, and falls back transparently
to stdlib `zlib` (`CODEC_ZLIB = 2`) when neither zstd backend is installed.
"""

from __future__ import annotations

import zlib

CODEC_ZSTD = 1
CODEC_ZLIB = 2
DEFAULT_ZSTD_LEVEL = 6
DEFAULT_ZLIB_LEVEL = 6

try:
    from compression import zstd as _stdlib_zstd
except ImportError:
    _stdlib_zstd = None

if _stdlib_zstd is not None:
    DEFAULT_CODEC = CODEC_ZSTD
    BACKEND_NAME = "compression.zstd"

    def _zstd_compress(raw: bytes, level: int) -> bytes:
        return _stdlib_zstd.compress(raw, level=level)

    def _zstd_decompress(blob: bytes) -> bytes:
        return _stdlib_zstd.decompress(blob)
else:
    try:
        import zstandard as _zstandard
    except ImportError:
        _zstandard = None

    if _zstandard is not None:
        DEFAULT_CODEC = CODEC_ZSTD
        BACKEND_NAME = "zstandard"
        _COMPRESSORS: dict[int, "_zstandard.ZstdCompressor"] = {}
        _DECOMPRESSOR = _zstandard.ZstdDecompressor()

        def _zstd_compress(raw: bytes, level: int) -> bytes:
            comp = _COMPRESSORS.get(level)
            if comp is None:
                comp = _zstandard.ZstdCompressor(level=level)
                _COMPRESSORS[level] = comp
            return comp.compress(raw)

        def _zstd_decompress(blob: bytes) -> bytes:
            return _DECOMPRESSOR.decompress(blob)
    else:
        DEFAULT_CODEC = CODEC_ZLIB
        BACKEND_NAME = "zlib"

        def _zstd_compress(raw: bytes, level: int) -> bytes:
            raise RuntimeError("Zstandard backend unavailable; install 'zstandard' or use Python 3.14+")

        def _zstd_decompress(blob: bytes) -> bytes:
            raise RuntimeError(
                "Shard contains zstd-compressed blobs (codec=1), but neither 'compression.zstd' "
                "nor 'zstandard' is installed in this Python environment. Run: pip install zstandard"
            )


def compress_osu(raw: bytes, level: int = DEFAULT_ZSTD_LEVEL, codec: int | None = None) -> tuple[int, bytes]:
    """Compress raw `.osu` bytes, returning `(codec_id, compressed_bytes)`."""
    chosen = DEFAULT_CODEC if codec is None else codec
    if chosen == CODEC_ZSTD:
        return CODEC_ZSTD, _zstd_compress(raw, level)
    if chosen == CODEC_ZLIB:
        return CODEC_ZLIB, zlib.compress(raw, level=min(9, max(1, level)))
    raise ValueError(f"Unsupported codec: {chosen}")


def decompress_osu(blob: bytes, codec: int = CODEC_ZSTD) -> bytes:
    """Decompress a shard blob back into exact raw `.osu` bytes."""
    if codec == CODEC_ZSTD:
        return _zstd_decompress(blob)
    if codec == CODEC_ZLIB:
        return zlib.decompress(blob)
    raise ValueError(f"Unsupported codec: {codec}")
