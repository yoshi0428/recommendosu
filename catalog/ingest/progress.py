"""Hybrid progress tracking: interactive `tqdm` bars on TTY + rotating structured logging to file and non-TTY."""

from __future__ import annotations

import logging
import sys
import time
from logging.handlers import RotatingFileHandler
from pathlib import Path
from typing import Any

try:
    from tqdm import tqdm as _tqdm
except ImportError:  # pragma: no cover
    _tqdm = None

INGEST_LOGGER_NAME = "catalog.ingest"
DEFAULT_LOG_MAX_BYTES = 10 * 1024 * 1024  # 10 MiB per file
DEFAULT_LOG_BACKUP_COUNT = 5
DEFAULT_HEARTBEAT_SECONDS = 60.0


def should_use_tqdm(no_progress: bool = False, stream: Any = None) -> bool:
    """Return `True` when `tqdm` is installed, not disabled, and `stream` is an interactive TTY."""
    if no_progress or _tqdm is None:
        return False
    target = sys.stderr if stream is None else stream
    isatty = getattr(target, "isatty", None)
    return bool(isatty and isatty())


class _TqdmStreamHandler(logging.StreamHandler):
    """Logging handler that writes via `tqdm.write()` so warnings never corrupt an active progress bar."""

    def emit(self, record: logging.LogRecord) -> None:
        try:
            msg = self.format(record)
            if _tqdm is not None:
                _tqdm.write(msg, file=self.stream)
            else:  # pragma: no cover
                self.stream.write(msg + self.terminator)
                self.flush()
        except Exception:  # pragma: no cover
            self.handleError(record)


def setup_ingest_logging(
    store_dir: str | Path,
    command: str,
    *,
    use_tqdm: bool = False,
    level: int = logging.INFO,
    max_bytes: int = DEFAULT_LOG_MAX_BYTES,
    backup_count: int = DEFAULT_LOG_BACKUP_COUNT,
) -> tuple[logging.Logger, Path]:
    """Configure the `catalog.ingest` logger with a rotating file handler and TTY-aware console handler.

    When `use_tqdm=True`, the console handler only emits `WARNING` and above (routed via
    `tqdm.write`) while `INFO` heartbeats still go to the rotating log file.
    When `use_tqdm=False` (non-TTY / `--no-progress`), `INFO` heartbeats also emit to stderr.
    """
    log_dir = Path(store_dir) / "logs"
    log_dir.mkdir(parents=True, exist_ok=True)
    log_path = log_dir / f"ingest_{command}.log"

    logger = logging.getLogger(INGEST_LOGGER_NAME)
    logger.setLevel(level)
    logger.propagate = False

    # Close and replace prior handlers so repeated CLI invocations (e.g. in tests) never duplicate output.
    while logger.handlers:
        existing = logger.handlers.pop()
        try:
            existing.close()
        except Exception:
            pass

    fmt = logging.Formatter("%(asctime)s [%(levelname)s] %(name)s: %(message)s", datefmt="%Y-%m-%d %H:%M:%S")

    file_handler = RotatingFileHandler(
        log_path,
        maxBytes=max_bytes,
        backupCount=backup_count,
        encoding="utf-8",
    )
    file_handler.setLevel(level)
    file_handler.setFormatter(fmt)
    logger.addHandler(file_handler)

    if use_tqdm:
        console_handler: logging.Handler = _TqdmStreamHandler(sys.stderr)
        console_handler.setLevel(logging.WARNING)
    else:
        console_handler = logging.StreamHandler(sys.stderr)
        console_handler.setLevel(level)
    console_handler.setFormatter(fmt)
    logger.addHandler(console_handler)

    return logger, log_path


def _format_duration(seconds: float) -> str:
    secs = max(0, int(seconds))
    h, rem = divmod(secs, 3600)
    m, s = divmod(rem, 60)
    if h > 0:
        return f"{h}h{m:02d}m{s:02d}s"
    if m > 0:
        return f"{m}m{s:02d}s"
    return f"{s}s"


class ProgressTracker:
    """Unified progress bar (`tqdm` on TTY) + periodic structured `INFO` heartbeat logger."""

    def __init__(
        self,
        desc: str,
        *,
        total: int | None = None,
        unit: str = "it",
        use_tqdm: bool = False,
        heartbeat_seconds: float = DEFAULT_HEARTBEAT_SECONDS,
        heartbeat_items: int | None = None,
        smoothing: float = 0.05,
        logger: logging.Logger | None = None,
    ):
        self.desc = desc
        self.total = total
        self.unit = unit
        self.use_tqdm = bool(use_tqdm and _tqdm is not None)
        self.heartbeat_seconds = heartbeat_seconds
        self.heartbeat_items = heartbeat_items
        self.smoothing = smoothing
        self.logger = logger or logging.getLogger(INGEST_LOGGER_NAME)

        self.count = 0
        self.postfix: dict[str, Any] = {}
        self._bar: Any = None
        self._start_mono = 0.0
        self._last_hb_mono = 0.0
        self._last_hb_count = 0

    def __enter__(self) -> "ProgressTracker":
        now = time.monotonic()
        self._start_mono = now
        self._last_hb_mono = now
        self._last_hb_count = 0
        if self.use_tqdm and _tqdm is not None:
            self._bar = _tqdm(
                total=self.total,
                desc=self.desc,
                unit=self.unit,
                smoothing=self.smoothing,
                dynamic_ncols=True,
                file=sys.stderr,
            )
        total_str = f"{self.total:,}" if self.total is not None else "unknown"
        self.logger.info("[%s] started (total=%s %s)", self.desc, total_str, self.unit)
        return self

    def update(self, n: int = 1, **postfix: Any) -> None:
        self.count += n
        if postfix:
            self.postfix.update(postfix)
        if self._bar is not None:
            if n:
                self._bar.update(n)
            if postfix:
                self._bar.set_postfix(self.postfix, refresh=False)

        now = time.monotonic()
        time_due = self.heartbeat_seconds > 0 and (now - self._last_hb_mono) >= self.heartbeat_seconds
        items_due = self.heartbeat_items is not None and (self.count - self._last_hb_count) >= self.heartbeat_items
        if time_due or items_due:
            self._emit_heartbeat(now, final=False)

    def _emit_heartbeat(self, now: float, *, final: bool) -> None:
        elapsed = max(now - self._start_mono, 1e-6)
        rate = self.count / elapsed
        if self.total is not None and self.total > 0:
            pct = min(100.0, 100.0 * self.count / self.total)
            eta = (self.total - self.count) / rate if rate > 0 and self.count < self.total else 0.0
            progress_part = f"{self.count:,}/{self.total:,} ({pct:.1f}%) eta={_format_duration(eta)}"
        else:
            progress_part = f"{self.count:,} {self.unit}"

        extra = " ".join(f"{k}={v}" for k, v in self.postfix.items())
        tag = "done" if final else "progress"
        self.logger.info(
            "[%s] %s: %s | rate=%.2f %s/s | elapsed=%s%s",
            self.desc,
            tag,
            progress_part,
            rate,
            self.unit,
            _format_duration(elapsed),
            f" | {extra}" if extra else "",
        )
        self._last_hb_mono = now
        self._last_hb_count = self.count

    def __exit__(self, exc_type, exc, tb) -> None:
        if self._bar is not None:
            self._bar.close()
            self._bar = None
        if exc_type is None:
            self._emit_heartbeat(time.monotonic(), final=True)
        else:
            self.logger.error("[%s] aborted at %d %s: %s: %s", self.desc, self.count, self.unit, exc_type.__name__, exc)
