"""Stage 1: osu! API v2 discovery (`initial`) and incremental monthly sync (`monthly`)."""

from __future__ import annotations

import json
import logging
import math
import os
import secrets
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Callable

from catalog.ingest.progress import DEFAULT_HEARTBEAT_SECONDS, ProgressTracker
from catalog.ingest.state_db import IngestStateDB, VOLATILE_STATUSES

log = logging.getLogger(__name__)

API_BASE = "https://osu.ppy.sh/api/v2"
TOKEN_URL = "https://osu.ppy.sh/oauth/token"
USER_AGENT = "recommendosu-catalog/1.0"
DEFAULT_REQUEST_INTERVAL = 1.07  # <= 56 req/min
MAX_RETRIES = 6
BATCH_SIZE = 50
_RNG = secrets.SystemRandom()


def load_dotenv_file(env_path: str | Path = ".env") -> dict[str, str]:
    """Read key=value pairs from a `.env` file without requiring python-dotenv."""
    path = Path(env_path)
    out: dict[str, str] = {}
    if not path.exists():
        return out
    for raw_line in path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        out[key.strip()] = value.strip().strip('"').strip("'")
    return out


class OsuApiV2Client:
    """Rate-limited osu! API v2 client-credentials client using stdlib HTTP and an honest User-Agent."""

    def __init__(
        self,
        client_id: str | None = None,
        client_secret: str | None = None,
        *,
        env_path: str | Path | None = ".env",
        request_interval: float = DEFAULT_REQUEST_INTERVAL,
        timeout: float = 30.0,
    ):
        file_env = load_dotenv_file(env_path) if env_path else {}
        self.client_id = client_id or os.getenv("OSU_CLIENT_ID") or file_env.get("OSU_CLIENT_ID")
        self.client_secret = client_secret or os.getenv("OSU_CLIENT_SECRET") or file_env.get("OSU_CLIENT_SECRET")
        if not self.client_id or not self.client_secret:
            raise ValueError("Missing OSU_CLIENT_ID or OSU_CLIENT_SECRET in environment or .env")
        self.request_interval = request_interval
        self.timeout = timeout
        self.access_token: str | None = None
        self._expires_at = 0.0
        self._last_request = 0.0

    def authenticate(self) -> None:
        body = urllib.parse.urlencode(
            {
                "client_id": self.client_id,
                "client_secret": self.client_secret,
                "grant_type": "client_credentials",
                "scope": "public",
            }
        ).encode("utf-8")
        req = urllib.request.Request(
            TOKEN_URL,
            data=body,
            headers={
                "Accept": "application/json",
                "Content-Type": "application/x-www-form-urlencoded",
                "User-Agent": USER_AGENT,
            },
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=self.timeout) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        self.access_token = data["access_token"]
        self._expires_at = time.monotonic() + float(data.get("expires_in", 3600)) - 60.0

    def _pace(self) -> None:
        wait = self.request_interval - (time.monotonic() - self._last_request)
        if wait > 0:
            time.sleep(wait)
        self._last_request = time.monotonic()

    def _retry_delay_for_http_error(self, exc: urllib.error.HTTPError, endpoint: str, attempt: int) -> float | None:
        if exc.code == 429:
            retry_after = exc.headers.get("Retry-After")
            if retry_after and retry_after.replace(".", "", 1).isdigit():
                delay = float(retry_after)
            else:
                delay = min(300.0, (2.0**attempt) * 2.0 + _RNG.random())
            log.warning("osu! API 429 on %s (attempt %d/%d); backing off %.1fs", endpoint, attempt + 1, MAX_RETRIES, delay)
            return delay
        if 500 <= exc.code < 600 and attempt < MAX_RETRIES - 1:
            delay = min(120.0, (2.0**attempt) + _RNG.random())
            log.warning("osu! API HTTP %d on %s (attempt %d/%d); retrying in %.1fs", exc.code, endpoint, attempt + 1, MAX_RETRIES, delay)
            return delay
        return None

    def _execute_get_once(self, url: str) -> dict[str, Any]:
        req = urllib.request.Request(
            url,
            headers={
                "Authorization": f"Bearer {self.access_token}",
                "Accept": "application/json",
                "User-Agent": USER_AGENT,
            },
        )
        with urllib.request.urlopen(req, timeout=self.timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))

    def _handle_request_error(self, exc: urllib.error.URLError, endpoint: str, attempt: int) -> float | None:
        if isinstance(exc, urllib.error.HTTPError):
            if exc.code == 401:
                self.authenticate()
                return 0.0
            return self._retry_delay_for_http_error(exc, endpoint, attempt)
        if attempt >= MAX_RETRIES - 1:
            return None
        delay = min(120.0, (2.0**attempt) + _RNG.random())
        log.warning("osu! API network error on %s (%s); retrying in %.1fs", endpoint, exc, delay)
        return delay

    def get(self, endpoint: str, params: Any = None) -> dict[str, Any]:
        """Authenticated GET with 1 req/s pacing, 401 refresh, and exponential backoff on 429/5xx."""
        if not self.access_token or time.monotonic() >= self._expires_at:
            self.authenticate()
        url = f"{API_BASE}{endpoint}"
        if params:
            url = f"{url}?{urllib.parse.urlencode(params, doseq=True)}"

        for attempt in range(MAX_RETRIES):
            self._pace()
            try:
                return self._execute_get_once(url)
            except urllib.error.URLError as exc:
                delay = self._handle_request_error(exc, endpoint, attempt)
                if delay is None:
                    raise
                if delay > 0:
                    time.sleep(delay)

        raise RuntimeError(f"osu! API v2 request failed after {MAX_RETRIES} attempts: {endpoint}")

    def search_beatmapsets(
        self,
        *,
        mode: int = 0,
        status: str = "any",
        sort: str = "updated_asc",
        nsfw: bool = True,
        cursor_string: str | None = None,
    ) -> dict[str, Any]:
        params: dict[str, Any] = {
            "m": mode,
            "s": status,
            "sort": sort,
            "nsfw": "true" if nsfw else "false",
        }
        if cursor_string:
            params["cursor_string"] = cursor_string
        return self.get("/beatmapsets/search", params=params)

    def get_beatmaps_batch(self, beatmap_ids: list[int]) -> list[dict[str, Any]]:
        """Batch-lookup up to 50 beatmaps per API call (`GET /api/v2/beatmaps?ids[]=...`)."""
        results: list[dict[str, Any]] = []
        for i in range(0, len(beatmap_ids), BATCH_SIZE):
            chunk = beatmap_ids[i : i + BATCH_SIZE]
            payload = self.get("/beatmaps", params=[("ids[]", int(bid)) for bid in chunk])
            results.extend(payload.get("beatmaps", []))
        return results


def _parse_iso_ts(ts_str: str | None) -> datetime | None:
    if not ts_str:
        return None
    try:
        return datetime.fromisoformat(ts_str.replace("Z", "+00:00"))
    except ValueError:
        return None


def _is_before_cutoff(ts_str: str | None, cutoff_dt: datetime | None) -> bool:
    if cutoff_dt is None:
        return False
    ts_dt = _parse_iso_ts(ts_str)
    return ts_dt is not None and ts_dt < cutoff_dt


def _ingest_search_page(
    state_db: IngestStateDB,
    bsets: list[dict[str, Any]],
    totals: dict[str, int],
    newest_ts: str | None,
    *,
    date_field: str = "last_updated",
    date_slice: int = 7,
    cutoff_dt: datetime | None = None,
) -> tuple[str | None, str, bool]:
    now = time.time()
    reached_cutoff = False
    last_date = "-"
    for bset in bsets:
        ts_str = bset.get(date_field) or bset.get("last_updated")
        if ts_str:
            last_date = ts_str[:date_slice]
            newest_ts = ts_str if newest_ts is None else max(newest_ts, ts_str)
        counts = state_db.upsert_api_beatmapset(bset, now=now, commit=False)
        totals["sets"] += 1
        for k, v in counts.items():
            totals[k] += v
        reached_cutoff = reached_cutoff or _is_before_cutoff(ts_str, cutoff_dt)
    return newest_ts, last_date, reached_cutoff


def sync_initial(
    state_db: IngestStateDB,
    api_client: OsuApiV2Client,
    *,
    status: str = "any",
    sort: str = "updated_asc",
    checkpoint_name: str = "initial_asc",
    max_pages: int | None = None,
    progress_cb: Callable[[int, int, dict[str, int]], None] | None = None,
    use_tqdm: bool = False,
    heartbeat_seconds: float = DEFAULT_HEARTBEAT_SECONDS,
) -> dict[str, int]:
    """Walk all osu!standard beatmapsets via `beatmapsets/search` with per-page checkpointing."""
    cp = state_db.get_checkpoint(checkpoint_name)
    cursor = cp["cursor_string"] if cp else None
    watermark_ts = cp["watermark_ts"] if cp else None

    totals = {"pages": 0, "sets": 0, "new": 0, "stale": 0, "status_dirty": 0, "unchanged": 0, "revived": 0}
    with ProgressTracker(
        f"sync:{status}",
        total=None,
        unit="set",
        use_tqdm=use_tqdm,
        heartbeat_seconds=heartbeat_seconds,
        logger=log,
    ) as bar:
        while max_pages is None or totals["pages"] < max_pages:
            payload = api_client.search_beatmapsets(mode=0, status=status, sort=sort, cursor_string=cursor)
            bsets = payload.get("beatmapsets", [])
            if not bsets:
                state_db.save_checkpoint(checkpoint_name, cursor_string=None, watermark_ts=watermark_ts, completed_at=time.time())
                break

            watermark_ts, last_date, _ = _ingest_search_page(state_db, bsets, totals, watermark_ts)
            next_cursor = payload.get("cursor_string")
            totals["pages"] += 1
            state_db.save_checkpoint(
                checkpoint_name,
                cursor_string=next_cursor,
                watermark_ts=watermark_ts,
                completed_at=None if next_cursor else time.time(),
            )
            bar.update(len(bsets), cursor=last_date, new=totals["new"], stale=totals["stale"], dirty=totals["status_dirty"])
            if progress_cb:
                progress_cb(totals["pages"], totals["sets"], totals)
            if not next_cursor:
                break
            cursor = next_cursor

    return totals


def _run_batch_verify_pass(
    state_db: IngestStateDB,
    api_client: OsuApiV2Client,
    beatmap_ids: list[int],
    stats: dict[str, int],
    *,
    count_checked: bool = True,
    bar: ProgressTracker | None = None,
) -> list[int]:
    """Verify `beatmap_ids` in 50-ID chunks and return any IDs omitted from API responses."""
    missing: list[int] = []
    for i in range(0, len(beatmap_ids), BATCH_SIZE):
        chunk = beatmap_ids[i : i + BATCH_SIZE]
        returned = api_client.get_beatmaps_batch(chunk)
        returned_ids: set[int] = set()
        now = time.time()
        for bm in returned:
            returned_ids.add(int(bm["id"]))
            outcome = state_db.upsert_api_beatmap_standalone(bm, now=now)
            if outcome is not None:
                stats[outcome] += 1
        missing.extend(bid for bid in chunk if bid not in returned_ids)
        if count_checked:
            stats["checked"] += len(chunk)
        state_db.conn.commit()
        if bar is not None:
            bar.update(len(chunk), dirty=stats["status_dirty"], stale=stats["stale"], miss=len(missing))
    return missing


def _verify_batch_ids(
    state_db: IngestStateDB,
    api_client: OsuApiV2Client,
    beatmap_ids: list[int],
    *,
    confirm_deletions: bool = True,
    desc: str = "sync:batch",
    use_tqdm: bool = False,
    heartbeat_seconds: float = DEFAULT_HEARTBEAT_SECONDS,
) -> dict[str, int]:
    """Batch-check `beatmap_ids` in groups of 50, updating status/MD5 and marking confirmed deletions."""
    stats = {"checked": 0, "new": 0, "stale": 0, "status_dirty": 0, "unchanged": 0, "revived": 0, "deleted": 0}
    if not beatmap_ids:
        return stats

    with ProgressTracker(
        desc,
        total=len(beatmap_ids),
        unit="map",
        use_tqdm=use_tqdm,
        heartbeat_seconds=heartbeat_seconds,
        logger=log,
    ) as bar:
        missing_first_pass = _run_batch_verify_pass(state_db, api_client, beatmap_ids, stats, count_checked=True, bar=bar)

    if not missing_first_pass:
        return stats

    # Re-check missing IDs once to protect against transient API omissions before marking deleted.
    still_missing = (
        _run_batch_verify_pass(state_db, api_client, missing_first_pass, stats, count_checked=False)
        if confirm_deletions
        else missing_first_pass
    )
    if still_missing:
        now = time.time()
        for bid in still_missing:
            state_db.mark_deleted(bid, now=now, commit=False)
            stats["deleted"] += 1
        state_db.conn.commit()
        log.info("[%s] confirmed %d deleted beatmaps", desc, len(still_missing))

    return stats


def _walk_until_watermark(
    state_db: IngestStateDB,
    api_client: OsuApiV2Client,
    *,
    status: str,
    sort: str,
    date_field: str,
    cutoff_dt: datetime | None,
    max_pages: int | None = None,
    desc: str = "sync:delta",
    use_tqdm: bool = False,
    heartbeat_seconds: float = DEFAULT_HEARTBEAT_SECONDS,
) -> tuple[dict[str, int], str | None]:
    """Walk descending search results until `date_field < cutoff_dt`."""
    totals = {"pages": 0, "sets": 0, "new": 0, "stale": 0, "status_dirty": 0, "unchanged": 0, "revived": 0}
    cursor = None
    newest_ts: str | None = None

    with ProgressTracker(
        desc,
        total=None,
        unit="set",
        use_tqdm=use_tqdm,
        heartbeat_seconds=heartbeat_seconds,
        logger=log,
    ) as bar:
        while max_pages is None or totals["pages"] < max_pages:
            payload = api_client.search_beatmapsets(mode=0, status=status, sort=sort, cursor_string=cursor)
            bsets = payload.get("beatmapsets", [])
            if not bsets:
                break

            newest_ts, last_date, reached_cutoff = _ingest_search_page(
                state_db, bsets, totals, newest_ts, date_field=date_field, date_slice=10, cutoff_dt=cutoff_dt
            )
            state_db.conn.commit()
            totals["pages"] += 1
            bar.update(len(bsets), date=last_date, new=totals["new"], stale=totals["stale"])
            cursor = payload.get("cursor_string")
            if reached_cutoff or not cursor:
                break

    return totals, newest_ts


def _select_graveyard_sweep_ids(
    state_db: IngestStateDB,
    graveyard_sweep_fraction: float,
    max_graveyard_sweep: int | None,
) -> list[int]:
    if graveyard_sweep_fraction <= 0:
        return []
    gy_total = state_db.conn.execute(
        "SELECT COUNT(*) FROM beatmaps WHERE deleted_at IS NULL AND status = 'graveyard'"
    ).fetchone()[0]
    sweep_limit = math.ceil(gy_total * graveyard_sweep_fraction)
    if max_graveyard_sweep is not None:
        sweep_limit = min(sweep_limit, max_graveyard_sweep)
    if sweep_limit <= 0:
        return []
    return [
        r["beatmap_id"]
        for r in state_db.conn.execute(
            """
            SELECT beatmap_id FROM beatmaps
            WHERE deleted_at IS NULL AND status = 'graveyard'
            ORDER BY last_checked_at ASC, beatmap_id ASC
            LIMIT ?
            """,
            (sweep_limit,),
        ).fetchall()
    ]


def sync_monthly(
    state_db: IngestStateDB,
    api_client: OsuApiV2Client,
    *,
    overlap_hours: int = 48,
    graveyard_sweep_fraction: float = 1.0 / 12.0,
    max_pages_per_pass: int | None = None,
    max_graveyard_sweep: int | None = None,
    use_tqdm: bool = False,
    heartbeat_seconds: float = DEFAULT_HEARTBEAT_SECONDS,
) -> dict[str, Any]:
    """Run all 4 monthly incremental sync passes:

    1. `s=any&sort=updated_desc` back to watermark - overlap (new uploads, MD5 edits, revivals).
    2. 50-ID batch check on all volatile (`qualified`, `pending`, `wip`) beatmaps (silent auto-graveyard & deletions).
    3. `s=ranked` and `s=loved` (`sort=ranked_desc`) back to watermark - overlap (`graveyard -> loved`, rankings).
    4. Rolling graveyard liveness sweep on the oldest-checked `graveyard_sweep_fraction` of graveyard maps.
    """
    cp = state_db.get_checkpoint("monthly_updated_desc") or state_db.get_checkpoint("initial_asc")
    watermark_str = cp["watermark_ts"] if cp else None
    watermark_dt = _parse_iso_ts(watermark_str)
    cutoff_dt = (watermark_dt - timedelta(hours=overlap_hours)) if watermark_dt else None

    p1_stats, newest_updated = _walk_until_watermark(
        state_db,
        api_client,
        status="any",
        sort="updated_desc",
        date_field="last_updated",
        cutoff_dt=cutoff_dt,
        max_pages=max_pages_per_pass,
        desc="monthly:updated",
        use_tqdm=use_tqdm,
        heartbeat_seconds=heartbeat_seconds,
    )

    placeholders = ",".join("?" * len(VOLATILE_STATUSES))
    volatile_ids = [
        r["beatmap_id"]
        for r in state_db.conn.execute(
            f"SELECT beatmap_id FROM beatmaps WHERE deleted_at IS NULL AND status IN ({placeholders}) ORDER BY beatmap_id",
            VOLATILE_STATUSES,
        ).fetchall()
    ]
    p2_stats = _verify_batch_ids(
        state_db,
        api_client,
        volatile_ids,
        confirm_deletions=True,
        desc="monthly:volatile",
        use_tqdm=use_tqdm,
        heartbeat_seconds=heartbeat_seconds,
    )

    p3_ranked, _ = _walk_until_watermark(
        state_db,
        api_client,
        status="ranked",
        sort="ranked_desc",
        date_field="ranked_date",
        cutoff_dt=cutoff_dt,
        max_pages=max_pages_per_pass or 20,
        desc="monthly:ranked",
        use_tqdm=use_tqdm,
        heartbeat_seconds=heartbeat_seconds,
    )
    p3_loved, _ = _walk_until_watermark(
        state_db,
        api_client,
        status="loved",
        sort="ranked_desc",
        date_field="ranked_date",
        cutoff_dt=cutoff_dt,
        max_pages=max_pages_per_pass or 20,
        desc="monthly:loved",
        use_tqdm=use_tqdm,
        heartbeat_seconds=heartbeat_seconds,
    )

    gy_ids = _select_graveyard_sweep_ids(state_db, graveyard_sweep_fraction, max_graveyard_sweep)
    p4_stats = _verify_batch_ids(
        state_db,
        api_client,
        gy_ids,
        confirm_deletions=True,
        desc="monthly:graveyard",
        use_tqdm=use_tqdm,
        heartbeat_seconds=heartbeat_seconds,
    )

    new_watermark = newest_updated or watermark_str or datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    state_db.save_checkpoint(
        "monthly_updated_desc",
        cursor_string=None,
        watermark_ts=new_watermark,
        completed_at=time.time(),
    )

    return {
        "pass1_updated_desc": p1_stats,
        "pass2_volatile_batch": p2_stats,
        "pass3_ranked_desc": p3_ranked,
        "pass3_loved_desc": p3_loved,
        "pass4_graveyard_sweep": p4_stats,
        "new_watermark": new_watermark,
    }
