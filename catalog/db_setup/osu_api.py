"""Minimal osu! API v2 client-credentials client for offline catalog ID resolution."""

import os
import secrets
import time

import httpx
from dotenv import load_dotenv

load_dotenv()

API_BASE = "https://osu.ppy.sh/api/v2"
TOKEN_URL = "https://osu.ppy.sh/oauth/token"
MAX_RETRIES = 5
REQUEST_INTERVAL = 1.07  # <= 60 req/min
_JITTER_RNG = secrets.SystemRandom()


class OsuAPINotFoundError(Exception):
    """Raised when the osu! API responds with 404 Not Found."""


class AppOsuAPIClient:
    """Client-credentials osu! API v2 client for offline scripts (`populate.py` / `beatmap_id_resolution.py`)."""

    def __init__(self, client_id=None, client_secret=None):
        """Initialize the client with explicit or environment OAuth credentials.

        Args:
            client_id (str | int | None): osu! OAuth client ID; defaults to
                `OSU_CLIENT_ID` from the environment.
            client_secret (str | None): osu! OAuth client secret; defaults to
                `OSU_CLIENT_SECRET` from the environment.

        Raises:
            ValueError: If either `client_id` or `client_secret` is missing.
        """
        self.client_id = client_id or os.getenv("OSU_CLIENT_ID")
        self.client_secret = client_secret or os.getenv("OSU_CLIENT_SECRET")
        if not self.client_id or not self.client_secret:
            raise ValueError("Missing OSU_CLIENT_ID or OSU_CLIENT_SECRET in environment.")
        self.access_token = None
        self._expires_at = 0.0
        self._last_request = 0.0
        self._http = httpx.Client(timeout=30.0)

    def authenticate(self):
        """Fetch a fresh OAuth2 client-credentials bearer token from osu!.

        Returns:
            None

        Raises:
            httpx.HTTPStatusError: If the token endpoint returns an error status.
            httpx.HTTPError: On network or timeout errors.
        """
        resp = self._http.post(
            TOKEN_URL,
            data={
                "client_id": self.client_id,
                "client_secret": self.client_secret,
                "grant_type": "client_credentials",
                "scope": "public",
            },
            headers={"Accept": "application/json"},
        )
        resp.raise_for_status()
        data = resp.json()
        self.access_token = data["access_token"]
        # Subtract 60s safety margin so tokens refresh before mid-request expiry due to clock skew or latency.
        self._expires_at = time.monotonic() + data.get("expires_in", 3600) - 60

    def get(self, endpoint, params=None):
        """Send a rate-limited authenticated GET request to osu! API v2.

        Automatically refreshes expired/401 tokens and retries HTTP 429 and 5xx
        responses up to `MAX_RETRIES` times.

        Args:
            endpoint (str): API path starting with `/` (e.g. `"/beatmaps/lookup"`).
            params (Mapping[str, object] | None): Optional query string parameters.

        Returns:
            dict | list: Parsed JSON response payload.

        Raises:
            OsuAPINotFoundError: On HTTP 404 responses.
            httpx.HTTPStatusError: On non-retryable 4xx/5xx error statuses.
            httpx.HTTPError: On network or timeout failures.
            RuntimeError: If all retry attempts fail without a terminal response.
        """
        if not self.access_token or time.monotonic() >= self._expires_at:
            self.authenticate()

        url = f"{API_BASE}{endpoint}"
        for attempt in range(MAX_RETRIES):
            wait = REQUEST_INTERVAL - (time.monotonic() - self._last_request)
            if wait > 0:
                time.sleep(wait)
            self._last_request = time.monotonic()

            resp = self._http.get(
                url,
                params=params,
                headers={"Authorization": f"Bearer {self.access_token}", "Accept": "application/json"},
            )
            if resp.status_code == 401:
                self.authenticate()
                continue
            if resp.status_code == 404:
                raise OsuAPINotFoundError(f"404 Not Found: {url}")
            if resp.status_code == 429:
                delay = float(resp.headers.get("Retry-After", 2**attempt + _JITTER_RNG.random()))
                time.sleep(delay)
                continue
            if 500 <= resp.status_code < 600 and attempt < MAX_RETRIES - 1:
                time.sleep(2**attempt + _JITTER_RNG.random())
                continue
            resp.raise_for_status()
            return resp.json()

        raise RuntimeError(f"osu! API request failed after {MAX_RETRIES} attempts: {url}")
