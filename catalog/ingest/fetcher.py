"""Stage 2: Multi-worker direct `.osu` beatmap fetcher with `requests.Session`
keep-alive pooling, gzip wire compression, per-host rate-limit awareness,
cross-mirror failover, and strict MD5 verification.
"""

from __future__ import annotations

import hashlib
import logging
import math
import queue
import secrets
import threading
import time
from collections import Counter, deque
from dataclasses import dataclass, field
from email.utils import parsedate_to_datetime
from typing import Any, Callable

import requests
from requests.adapters import HTTPAdapter

from catalog.ingest.progress import DEFAULT_HEARTBEAT_SECONDS, ProgressTracker
from catalog.ingest.shard_store import OsuShardStore
from catalog.ingest.state_db import IngestStateDB

log = logging.getLogger(__name__)

HOST_OSU_DIRECT = "osu.direct"
HOST_OFFICIAL = "osu.ppy.sh"
MIRROR_UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
)
OFFICIAL_UA = "recommendosu-catalog/1.0"
_RNG = secrets.SystemRandom()

# Calibrated from live probes: osu.ppy.sh drains at 2.0 req/s; osu.direct ~650/hr.
DEFAULT_HOST_INTERVALS = {HOST_OFFICIAL: 0.52, HOST_OSU_DIRECT: 5.5}
DEFAULT_WORKERS_PER_HOST = {HOST_OFFICIAL: 2, HOST_OSU_DIRECT: 1}
_PROACTIVE_REMAINING_FLOOR = {HOST_OSU_DIRECT: 4}
_MAX_INTERVAL_BY_HOST = {HOST_OFFICIAL: 1.5, HOST_OSU_DIRECT: 15.0}

DAILY_WINDOW_SECONDS = 86400.0
MAX_COOLDOWN_SECONDS = 3700.0
MAX_INLINE_WAIT_COOLDOWN = 120.0
MAX_429_RETRIES_PER_TASK = 2
MAX_REDIRECTS = 3
OFFICIAL_403_COOLDOWN_SECONDS = 60.0
TRANSIENT_4XX_COOLDOWN_SECONDS = 30.0
_TRANSIENT_4XX = frozenset({408, 424})
COMMIT_EVERY_DIFFS = 50
COMMIT_INTERVAL_SECONDS = 5.0
DEFAULT_BATCH_SETS = 250

_THIRD_PARTY_DIRECT_MIRRORS: tuple[tuple[str, str, str], ...] = (
    (HOST_OSU_DIRECT, "osudirect_osu", f"https://{HOST_OSU_DIRECT}/api/osu/{{bid}}"),
)
_ALL_DIRECT_MIRRORS: tuple[tuple[str, str, str], ...] = (
    (HOST_OFFICIAL, "official_osu", f"https://{HOST_OFFICIAL}/osu/{{bid}}"),
    *_THIRD_PARTY_DIRECT_MIRRORS,
)


@dataclass
class HttpResult:
    status: int
    headers: dict[str, str]
    body: bytes
    final_url: str
    error: str | None = None
    wire_bytes: int = 0


def _first_header(headers: dict[str, str], *keys: str) -> str | None:
    for key in keys:
        if key in headers:
            return headers[key]
    return None


def _parse_header_int(headers: dict[str, str], *keys: str) -> int | None:
    raw = _first_header(headers, *keys)
    try:
        return int(raw.strip()) if raw is not None else None
    except ValueError:
        return None


def _parse_reset_delay(raw: Any, *, now_wall: float | None = None) -> float | None:
    """Parse relative seconds, Unix epoch, or HTTP-date reset header into seconds from now."""
    if raw is None:
        return None
    text = str(raw).strip()
    if not text:
        return None
    now = time.time() if now_wall is None else now_wall
    try:
        val = float(text)
    except ValueError:
        try:
            return max(0.0, parsedate_to_datetime(text).timestamp() - now)
        except (TypeError, ValueError):
            return None
    if not math.isfinite(val) or val < 0:
        return None
    return max(0.0, val - now) if val > 1_000_000_000.0 else val


def _parse_retry_after_delay(
    headers: dict[str, str], fallback: float, max_delay: float = MAX_COOLDOWN_SECONDS
) -> float:
    for key in ("retry-after", "x-download-budget-reset", "x-ratelimit-reset", "ratelimit-reset"):
        parsed = _parse_reset_delay(headers.get(key))
        if parsed is not None:
            return min(max(parsed, 0.0), max_delay)
    return min(fallback, max_delay)


class HostPacer:
    """Thread-safe per-host rate limiter backed by thread-local `requests.Session` pools."""

    def __init__(
        self,
        intervals: dict[str, float] | None = None,
        *,
        daily_caps: dict[str, int] | None = None,
        daily_window_seconds: float = DAILY_WINDOW_SECONDS,
        max_retries: int = 3,
        initial_backoff: float = 3.0,
        max_backoff: float = 60.0,
        max_cooldown: float = MAX_COOLDOWN_SECONDS,
        timeout: float = 20.0,
    ):
        self.intervals = {**DEFAULT_HOST_INTERVALS, **(intervals or {})}
        self.daily_caps = dict(daily_caps or {})
        self.daily_window_seconds = daily_window_seconds
        self.max_retries = max_retries
        self.initial_backoff = initial_backoff
        self.max_backoff = max_backoff
        self.max_cooldown = max_cooldown
        self.timeout = timeout
        self._meta_lock = threading.Lock()
        self._host_locks: dict[str, threading.Lock] = {}
        self._next_slot: dict[str, float] = {}
        self._cooldown_until: dict[str, float] = {}
        self._disabled_hosts: set[str] = set()
        self._call_times: dict[str, deque[float]] = {}
        self._local = threading.local()
        self._sessions: list[requests.Session] = []
        self.bytes_downloaded = 0

    def _session(self) -> requests.Session:
        sess = getattr(self._local, "session", None)
        if sess is None:
            sess = requests.Session()
            adapter = HTTPAdapter(pool_connections=4, pool_maxsize=4)
            sess.mount("https://", adapter)
            sess.mount("http://", adapter)
            sess.max_redirects = MAX_REDIRECTS
            self._local.session = sess
            with self._meta_lock:
                self._sessions.append(sess)
        return sess

    def close(self) -> None:
        with self._meta_lock:
            sessions, self._sessions = self._sessions, []
        for sess in sessions:
            sess.close()

    def _host_lock(self, host: str) -> threading.Lock:
        with self._meta_lock:
            return self._host_locks.setdefault(host, threading.Lock())

    def _prune_window_locked(self, host: str, now: float) -> deque[float]:
        dq = self._call_times.setdefault(host, deque())
        cutoff = now - self.daily_window_seconds
        while dq and dq[0] <= cutoff:
            dq.popleft()
        return dq

    def _record_call_locked(self, host: str, now: float) -> None:
        if (self.daily_caps.get(host) or 0) > 0:
            self._prune_window_locked(host, now).append(now)

    def disable_host(self, host: str) -> bool:
        with self._meta_lock:
            if host in self._disabled_hosts:
                return False
            self._disabled_hosts.add(host)
            return True

    def is_host_disabled(self, host: str) -> bool:
        with self._meta_lock:
            return host in self._disabled_hosts

    def can_call(self, host: str) -> bool:
        now = time.monotonic()
        with self._meta_lock:
            if host in self._disabled_hosts:
                return False
            cap = self.daily_caps.get(host)
            return cap is None or (cap > 0 and len(self._prune_window_locked(host, now)) < cap)

    def host_cooldown_remaining(self, host: str) -> float:
        now = time.monotonic()
        with self._meta_lock:
            if host in self._disabled_hosts:
                return float("inf")
            rem = max(0.0, self._cooldown_until.get(host, 0.0) - now)
            cap = self.daily_caps.get(host)
            if cap is not None:
                if cap <= 0:
                    return float("inf")
                dq = self._prune_window_locked(host, now)
                if len(dq) >= cap:
                    rem = max(rem, max(0.0, (dq[0] + self.daily_window_seconds) - now))
            return rem

    def record_cooldown(self, host: str, delay_seconds: float) -> float:
        clamped = min(max(delay_seconds, 0.0), self.max_cooldown)
        if clamped > 0.0:
            target = time.monotonic() + clamped
            with self._meta_lock:
                self._cooldown_until[host] = max(self._cooldown_until.get(host, 0.0), target)
        return clamped

    def relax_interval(self, host: str) -> float:
        max_iv = _MAX_INTERVAL_BY_HOST.get(host, 1.5)
        with self._host_lock(host):
            nxt = min(self.intervals.get(host, 1.0) * 1.25, max_iv)
            self.intervals[host] = nxt
            return nxt

    def _update_proactive_cooldown(self, host: str, headers: dict[str, str]) -> None:
        dl_rem = _parse_header_int(headers, "x-download-budget-remaining")
        if dl_rem is not None and dl_rem <= 0:
            self.record_cooldown(host, _parse_reset_delay(headers.get("x-download-budget-reset")) or 60.0)
            return
        floor = _PROACTIVE_REMAINING_FLOOR.get(host)
        rem = _parse_header_int(headers, "x-ratelimit-remaining", "ratelimit-remaining")
        if floor is not None and rem is not None and rem <= floor:
            raw = _first_header(headers, "x-ratelimit-reset", "ratelimit-reset")
            self.record_cooldown(host, min((_parse_reset_delay(raw) or 5.0) + 0.5, self.max_cooldown))
            return
        burst = _parse_header_int(headers, "x-ratelimit-burst-remaining", "ratelimit-burst-remaining")
        if burst is not None and burst <= 1:
            raw = _first_header(headers, "x-ratelimit-burst-reset", "ratelimit-burst-reset")
            self.record_cooldown(host, min((_parse_reset_delay(raw) or 2.0) + 0.25, 10.0))

    def _pace(self, host: str, *, fail_fast_429: bool = False) -> str | None:
        with self._host_lock(host):
            if not self.can_call(host):
                return f"daily_cap_reached:{host}"
            now = time.monotonic()
            with self._meta_lock:
                cd_until = self._cooldown_until.get(host, 0.0)
            if fail_fast_429 and cd_until > now:
                return f"host_in_cooldown:{host}"
            slot = max(now, self._next_slot.get(host, 0.0), cd_until)
            self._next_slot[host] = slot + self.intervals.get(host, 1.0)
            with self._meta_lock:
                self._record_call_locked(host, slot)
        wait = slot - time.monotonic()
        if wait > 0:
            time.sleep(wait)
        if fail_fast_429:
            with self._meta_lock:
                if self._cooldown_until.get(host, 0.0) > time.monotonic():
                    return f"host_in_cooldown:{host}"
        return None

    def _http_get(self, url: str, headers: dict[str, str]) -> HttpResult:
        try:
            resp = self._session().get(url, headers=headers, timeout=self.timeout)
        except requests.TooManyRedirects:
            return HttpResult(-1, {}, b"", url, error="too_many_redirects")
        resp_headers = {k.lower(): v for k, v in resp.headers.items()}
        body = resp.content
        wire = _parse_header_int(resp_headers, "content-length") or len(body)
        return HttpResult(resp.status_code, resp_headers, body, resp.url, wire_bytes=wire)

    def _backoff(self, attempt: int) -> float:
        base = min(self.initial_backoff * (2**attempt), self.max_backoff)
        return min(base * (1.0 + 0.25 * _RNG.random()), self.max_backoff)

    def _retry_delay(
        self, host: str, res: HttpResult, attempt: int, max_retries: int, *, fail_fast_429: bool, retry_5xx: bool
    ) -> float | None:
        if res.status == 429:
            delay = _parse_retry_after_delay(res.headers, self._backoff(attempt), self.max_cooldown)
            self.record_cooldown(host, delay)
            if host == HOST_OFFICIAL:
                self.relax_interval(host)
            return None if (fail_fast_429 or attempt >= max_retries) else min(delay, self.max_backoff)
        if res.status in (500, 502, 503, 504) and retry_5xx and attempt < max_retries:
            return self._backoff(attempt)
        return None

    def _try_request_once(
        self, host: str, url: str, hdrs: dict[str, str], attempt: int, retries: int, *, fail_fast_429: bool, retry_5xx: bool
    ) -> tuple[HttpResult | None, float | None]:
        blocked = self._pace(host, fail_fast_429=fail_fast_429)
        if blocked is not None:
            code = 0 if blocked.startswith("daily_cap_reached") else 429
            return HttpResult(code, {}, b"", url, error=blocked), None
        try:
            res = self._http_get(url, hdrs)
        except Exception as exc:
            if attempt >= retries:
                return HttpResult(-1, {}, b"", url, error=f"{type(exc).__name__}: {exc}"), None
            return None, self._backoff(attempt)

        self._update_proactive_cooldown(host, res.headers)
        wire = res.wire_bytes or len(res.body)
        if wire:
            with self._meta_lock:
                self.bytes_downloaded += wire
        if res.status < 400:
            return res, None
        delay = self._retry_delay(host, res, attempt, retries, fail_fast_429=fail_fast_429, retry_5xx=retry_5xx)
        if delay is None:
            res.error = res.error or f"HTTP {res.status}"
            return res, None
        return None, delay

    def request(
        self,
        host: str,
        url: str,
        *,
        headers: dict[str, str] | None = None,
        max_retries: int | None = None,
        fail_fast_429: bool = False,
        retry_5xx: bool = True,
    ) -> HttpResult:
        hdrs = {"User-Agent": OFFICIAL_UA if host == HOST_OFFICIAL else MIRROR_UA, "Accept-Encoding": "gzip", **(headers or {})}
        retries = self.max_retries if max_retries is None else max_retries
        for attempt in range(retries + 1):
            res, delay = self._try_request_once(
                host, url, hdrs, attempt, retries, fail_fast_429=fail_fast_429, retry_5xx=retry_5xx
            )
            if res is not None:
                return res
            time.sleep(delay or 0.0)
        return HttpResult(-1, {}, b"", url, error="retries_exhausted")


@dataclass
class FetchSummary:
    sets_processed: int = 0
    diffs_stored: int = 0
    diffs_stale_unresolved: int = 0
    diffs_missing_404: int = 0
    diffs_failed: int = 0
    bytes_downloaded: int = 0
    stored_by_source: Counter[str] = field(default_factory=Counter)


@dataclass
class _DiffTask:
    bid: int
    sid: int
    expected_md5: str | None
    tried_hosts: set[str] = field(default_factory=set)
    stale_seen: bool = False
    not_found_count: int = 0
    rate_limit_hits: int = 0


@dataclass
class _DiffOutcome:
    task: _DiffTask
    ok: bool
    source: str | None = None
    raw_bytes: bytes | None = None
    md5_hex: str | None = None


class _DirectDispatchState:
    """Thread-safe streaming work queue dispatching diffs across dedicated per-host mirror workers."""

    def __init__(self, all_hosts: tuple[str, ...]):
        self.cond = threading.Condition()
        self.pending: deque[_DiffTask] = deque()
        self.in_flight = 0
        self.all_hosts = all_hosts
        self.eof = False
        self.disabled_hosts: set[str] = set()
        self.done_queue: queue.Queue[_DiffOutcome | None] = queue.Queue()

    def pending_count(self) -> int:
        with self.cond:
            return len(self.pending)

    def enqueue_many(self, tasks: list[_DiffTask]) -> None:
        if not tasks:
            return
        with self.cond:
            self.pending.extend(tasks)
            self.cond.notify_all()

    def mark_eof(self) -> None:
        with self.cond:
            self.eof = True
            self.cond.notify_all()

    def mark_host_disabled(self, host: str) -> None:
        with self.cond:
            self.disabled_hosts.add(host)
            remaining: deque[_DiffTask] = deque()
            for task in self.pending:
                task.tried_hosts.add(host)
                if any(h not in task.tried_hosts for h in self.all_hosts):
                    remaining.append(task)
                else:
                    self.done_queue.put(_DiffOutcome(task=task, ok=False))
            self.pending = remaining
            self.cond.notify_all()

    def _pop_eligible_locked(self, host: str) -> _DiffTask | None:
        for idx, task in enumerate(self.pending):
            if host not in task.tried_hosts:
                del self.pending[idx]
                self.in_flight += 1
                return task
        return None

    def _drop_blocked_locked(self, pacer: HostPacer) -> None:
        if not self.pending:
            return
        remaining: deque[_DiffTask] = deque()
        for task in self.pending:
            untried = [h for h in self.all_hosts if h not in task.tried_hosts]
            if untried and all(pacer.host_cooldown_remaining(h) > MAX_INLINE_WAIT_COOLDOWN for h in untried):
                self.done_queue.put(_DiffOutcome(task=task, ok=False))
            else:
                remaining.append(task)
        self.pending = remaining

    def pop_next_for(self, host: str, pacer: HostPacer, stop_event: threading.Event) -> _DiffTask | None:
        with self.cond:
            while not stop_event.is_set():
                if pacer.is_host_disabled(host):
                    return None
                self._drop_blocked_locked(pacer)
                if self.eof and not self.pending and self.in_flight == 0:
                    return None
                cd = pacer.host_cooldown_remaining(host)
                if cd > 0:
                    self.cond.wait(timeout=min(cd, 0.25))
                    continue
                task = self._pop_eligible_locked(host)
                if task is not None:
                    return task
                self.cond.wait(timeout=0.25)
            return None

    def finish_ok(self, task: _DiffTask, source: str, raw: bytes, md5_hex: str) -> None:
        with self.cond:
            self.in_flight -= 1
            self.done_queue.put(_DiffOutcome(task=task, ok=True, source=source, raw_bytes=raw, md5_hex=md5_hex))
            self.cond.notify_all()

    def requeue_or_finish(self, task: _DiffTask) -> None:
        with self.cond:
            self.in_flight -= 1
            if self.disabled_hosts:
                task.tried_hosts.update(self.disabled_hosts)
            if any(h not in task.tried_hosts for h in self.all_hosts) and task.rate_limit_hits <= MAX_429_RETRIES_PER_TASK:
                self.pending.appendleft(task)
            else:
                self.done_queue.put(_DiffOutcome(task=task, ok=False))
            self.cond.notify_all()


def _handle_4xx_response(
    pacer: HostPacer, host: str, res: HttpResult, *, state: _DirectDispatchState | None = None
) -> None:
    if res.status in _TRANSIENT_4XX:
        pacer.record_cooldown(host, TRANSIENT_4XX_COOLDOWN_SECONDS)
        log.warning("HTTP %d from %s; pausing %.0fs", res.status, host, TRANSIENT_4XX_COOLDOWN_SECONDS)
    elif host == HOST_OFFICIAL:
        pacer.record_cooldown(host, OFFICIAL_403_COOLDOWN_SECONDS)
        log.warning(
            "HTTP %d from %s; pausing %.0fs and relaxing to %.2fs",
            res.status, host, OFFICIAL_403_COOLDOWN_SECONDS, pacer.relax_interval(host),
        )
    elif pacer.disable_host(host):
        log.warning("HTTP %d from %s; disabling mirror for remainder of run", res.status, host)
        if state is not None:
            state.mark_host_disabled(host)


def _route_direct_response(
    state: _DirectDispatchState, pacer: HostPacer, host: str, source_name: str, task: _DiffTask, res: HttpResult
) -> None:
    if res.status == 200 and res.body:
        actual_md5 = hashlib.md5(res.body, usedforsecurity=False).hexdigest()
        if task.expected_md5 is None or actual_md5 == task.expected_md5:
            state.finish_ok(task, source_name, res.body, actual_md5)
            return
        task.stale_seen = True
    elif res.status == 429:
        task.rate_limit_hits += 1
        state.requeue_or_finish(task)
        return
    elif res.status == 404:
        task.not_found_count += 1
    elif 400 <= res.status < 500:
        _handle_4xx_response(pacer, host, res, state=state)
    task.tried_hosts.add(host)
    state.requeue_or_finish(task)


def _mirror_worker_loop(
    state: _DirectDispatchState,
    pacer: HostPacer,
    host: str,
    source_name: str,
    url_tpl: str,
    stop_event: threading.Event,
) -> None:
    while not stop_event.is_set():
        task = state.pop_next_for(host, pacer, stop_event)
        if task is None:
            return
        res = pacer.request(host, url_tpl.format(bid=task.bid), max_retries=0, fail_fast_429=True, retry_5xx=False)
        _route_direct_response(state, pacer, host, source_name, task, res)


def _record_outcome(
    state_db: IngestStateDB, shard_store: OsuShardStore, outcome: _DiffOutcome, summary: FetchSummary, *, min_404: int
) -> None:
    task = outcome.task
    if outcome.ok and outcome.raw_bytes is not None and outcome.md5_hex is not None and outcome.source is not None:
        shard_store.put(task.bid, outcome.raw_bytes, outcome.source, expected_md5=outcome.md5_hex, commit=False)
        state_db.mark_fetched(task.bid, outcome.md5_hex, commit=False)
        summary.diffs_stored += 1
        summary.stored_by_source[outcome.source] += 1
        return
    if task.stale_seen:
        summary.diffs_stale_unresolved += 1
        state_db.mark_fetch_failed(task.bid, "stale_md5_on_all_mirrors", backoff_seconds=21600.0, commit=False)
    elif task.not_found_count >= min_404:
        summary.diffs_missing_404 += 1
        state_db.mark_fetch_failed(task.bid, "404_on_all_mirrors", permanent_missing=True, commit=False)
    else:
        summary.diffs_failed += 1
        state_db.mark_fetch_failed(task.bid, "transient_mirror_failure", backoff_seconds=1800.0, commit=False)


class _StreamFetcher:
    """Coordinates continuous DB refills, dedicated per-host worker threads, and batched commits."""

    def __init__(
        self,
        state_db: IngestStateDB,
        shard_store: OsuShardStore,
        pacer: HostPacer,
        mirrors: tuple[tuple[str, str, str], ...],
        workers_per_host: dict[str, int],
        *,
        max_sets: int | None,
        batch_sets: int,
        progress_cb: Callable[[FetchSummary], None] | None,
        bar: ProgressTracker,
    ):
        self.state_db = state_db
        self.shard_store = shard_store
        self.pacer = pacer
        self.mirrors = mirrors
        self.workers_per_host = workers_per_host
        self.max_sets = max_sets
        self.batch_sets = max(1, batch_sets)
        self.progress_cb = progress_cb
        self.bar = bar
        self.summary = FetchSummary()
        self.dispatch = _DirectDispatchState(tuple(host for host, _, _ in mirrors))
        self.stop_event = threading.Event()
        self.cursor_sid = 0
        self.enqueued_sets = 0
        self.total_enqueued = 0
        self.total_finished = 0
        self.eof = False
        self.sets_remaining: dict[int, int] = {}
        self.uncommitted = 0
        self.last_commit_at = time.monotonic()
        self.last_cb_sets = 0
        self.refill_watermark = max(32, sum(max(1, workers_per_host.get(h, 1)) for h, _, _ in mirrors) * 8)

    def _refill(self) -> None:
        if self.eof or self.dispatch.pending_count() >= self.refill_watermark:
            return
        limit = self.batch_sets if self.max_sets is None else min(self.batch_sets, self.max_sets - self.enqueued_sets)
        groups = self.state_db.get_fetch_batches(limit_sets=limit, after_sid=self.cursor_sid) if limit > 0 else []
        if not groups:
            self.eof = True
            self.dispatch.mark_eof()
            return
        self.cursor_sid = groups[-1][0]
        self.enqueued_sets += len(groups)
        tasks = []
        for sid, rows in groups:
            self.sets_remaining[sid] = len(rows)
            for r in rows:
                tasks.append(_DiffTask(bid=int(r["beatmap_id"]), sid=sid, expected_md5=(r["api_md5"] or "").lower() or None))
        self.total_enqueued += len(tasks)
        self.dispatch.enqueue_many(tasks)
        if self.max_sets is not None and self.enqueued_sets >= self.max_sets:
            self.eof = True
            self.dispatch.mark_eof()

    def _commit_if_due(self, *, force: bool = False) -> None:
        if self.uncommitted <= 0:
            return
        now = time.monotonic()
        if force or self.uncommitted >= COMMIT_EVERY_DIFFS or (now - self.last_commit_at) >= COMMIT_INTERVAL_SECONDS:
            self.shard_store.commit_all()
            self.state_db.conn.commit()
            self.uncommitted = 0
            self.last_commit_at = now

    def _handle_outcome(self, outcome: _DiffOutcome) -> None:
        self.total_finished += 1
        _record_outcome(self.state_db, self.shard_store, outcome, self.summary, min_404=len(self.mirrors))
        self.uncommitted += 1
        self.summary.bytes_downloaded = self.pacer.bytes_downloaded
        self.bar.update(
            1,
            stored=self.summary.diffs_stored,
            stale=self.summary.diffs_stale_unresolved,
            m404=self.summary.diffs_missing_404,
            MB=f"{self.summary.bytes_downloaded / 1e6:.1f}",
        )
        sid = outcome.task.sid
        rem = self.sets_remaining.get(sid, 1) - 1
        if rem > 0:
            self.sets_remaining[sid] = rem
            return
        self.sets_remaining.pop(sid, None)
        self.summary.sets_processed += 1
        if self.progress_cb is not None and (self.summary.sets_processed - self.last_cb_sets) >= self.batch_sets:
            self.last_cb_sets = self.summary.sets_processed
            self.progress_cb(self.summary)

    def _spawn_workers(self) -> list[threading.Thread]:
        workers = []
        for host, source_name, url_tpl in self.mirrors:
            for idx in range(max(1, self.workers_per_host.get(host, 1))):
                t = threading.Thread(
                    target=_mirror_worker_loop,
                    args=(self.dispatch, self.pacer, host, source_name, url_tpl, self.stop_event),
                    daemon=True,
                    name=f"fetch-{host}-{idx + 1}",
                )
                t.start()
                workers.append(t)
        return workers

    def _stop_and_drain(self, workers: list[threading.Thread]) -> None:
        self.stop_event.set()
        with self.dispatch.cond:
            self.dispatch.cond.notify_all()
        for w in workers:
            w.join(timeout=5.0)
        while True:
            try:
                outcome = self.dispatch.done_queue.get_nowait()
            except queue.Empty:
                break
            if outcome is not None and outcome.ok:
                _record_outcome(self.state_db, self.shard_store, outcome, self.summary, min_404=len(self.mirrors))
                self.uncommitted += 1
        self._commit_if_due(force=True)

    def run(self) -> FetchSummary:
        self._refill()
        if self.total_enqueued == 0:
            return self.summary
        workers = self._spawn_workers()
        try:
            while not self.eof or self.total_finished < self.total_enqueued:
                self._refill()
                try:
                    outcome = self.dispatch.done_queue.get(timeout=0.25)
                except queue.Empty:
                    self._commit_if_due()
                    if self.eof and not any(w.is_alive() for w in workers):
                        break
                    continue
                if outcome is not None:
                    self._handle_outcome(outcome)
                    self._commit_if_due()
        finally:
            self._stop_and_drain(workers)
        self.summary.bytes_downloaded = self.pacer.bytes_downloaded
        if self.progress_cb is not None and self.summary.sets_processed > self.last_cb_sets:
            self.progress_cb(self.summary)
        return self.summary


def _default_pacer(use_official_primary: bool, official_daily_cap: int | None) -> HostPacer:
    caps: dict[str, int] = {}
    if not use_official_primary:
        caps[HOST_OFFICIAL] = 0
    elif official_daily_cap is not None:
        caps[HOST_OFFICIAL] = official_daily_cap
    return HostPacer(daily_caps=caps)


def fetch_pending_beatmaps(
    state_db: IngestStateDB,
    shard_store: OsuShardStore,
    *,
    max_sets: int | None = None,
    batch_sets: int = DEFAULT_BATCH_SETS,
    use_official_primary: bool = True,
    official_daily_cap: int | None = None,
    workers_per_host: dict[str, int] | None = None,
    pacer: HostPacer | None = None,
    progress_cb: Callable[[FetchSummary], None] | None = None,
    use_tqdm: bool = False,
    heartbeat_seconds: float = DEFAULT_HEARTBEAT_SECONDS,
) -> FetchSummary:
    """Fetch pending/stale osu!standard beatmaps concurrently across mirrors into compressed shards."""
    mirrors = _ALL_DIRECT_MIRRORS if use_official_primary else _THIRD_PARTY_DIRECT_MIRRORS
    effective_pacer = pacer or _default_pacer(use_official_primary, official_daily_cap)
    eff_workers = {**DEFAULT_WORKERS_PER_HOST, **(workers_per_host or {})}
    planned_diffs = state_db.count_fetch_diffs(limit_sets=max_sets)

    try:
        with ProgressTracker(
            "fetch", total=planned_diffs, unit="diff", use_tqdm=use_tqdm, heartbeat_seconds=heartbeat_seconds, logger=log
        ) as bar:
            return _StreamFetcher(
                state_db,
                shard_store,
                effective_pacer,
                mirrors,
                eff_workers,
                max_sets=max_sets,
                batch_sets=batch_sets,
                progress_cb=progress_cb,
                bar=bar,
            ).run()
    finally:
        if pacer is None:
            effective_pacer.close()


def download_osu_bytes(beatmap_id: int | str, *, timeout: float = 20.0, use_official: bool = True) -> bytes | None:
    """Download a single `.osu` file with gzip compression and multi-mirror fallback."""
    mirrors = _ALL_DIRECT_MIRRORS if use_official else _THIRD_PARTY_DIRECT_MIRRORS
    for host, _source, url_tpl in mirrors:
        ua = OFFICIAL_UA if host == HOST_OFFICIAL else MIRROR_UA
        try:
            resp = requests.get(url_tpl.format(bid=beatmap_id), headers={"User-Agent": ua}, timeout=timeout)
            if resp.status_code == 200 and resp.content:
                return resp.content
        except requests.RequestException:
            continue
    return None
