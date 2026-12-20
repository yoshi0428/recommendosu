from unittest.mock import MagicMock

import httpx
import pytest

from catalog.db_setup import osu_api
from catalog.db_setup.osu_api import AppOsuAPIClient, OsuAPINotFoundError


def _make_response(status_code=200, json_data=None, headers=None, url="https://osu.ppy.sh/api/v2/test"):
    request = httpx.Request("GET", url)
    resp = httpx.Response(status_code=status_code, json=json_data, headers=headers, request=request)
    return resp


def test_init_requires_credentials(monkeypatch):
    monkeypatch.delenv("OSU_CLIENT_ID", raising=False)
    monkeypatch.delenv("OSU_CLIENT_SECRET", raising=False)
    with pytest.raises(ValueError, match="Missing OSU_CLIENT_ID or OSU_CLIENT_SECRET"):
        AppOsuAPIClient()

    with pytest.raises(ValueError, match="Missing OSU_CLIENT_ID or OSU_CLIENT_SECRET"):
        AppOsuAPIClient(client_id="123")


def test_authenticate_sets_token_and_expiry(monkeypatch):
    monkeypatch.setattr(osu_api.time, "monotonic", lambda: 1000.0)
    client = AppOsuAPIClient(client_id="123", client_secret="secret")
    mock_http = MagicMock()
    mock_http.post.return_value = _make_response(
        200, {"access_token": "tok_abc", "expires_in": 3600}, url=osu_api.TOKEN_URL
    )
    client._http = mock_http

    client.authenticate()

    assert client.access_token == "tok_abc"
    assert client._expires_at == 1000.0 + 3600 - 60
    mock_http.post.assert_called_once()


def test_get_auto_authenticates_and_rate_limits(monkeypatch):
    sleeps = []
    # Monotonic advances gently so wait > 0 triggers on second request
    clock = iter([100.0, 100.0, 100.1, 100.1, 100.2, 100.5, 100.5, 100.5])
    monkeypatch.setattr(osu_api.time, "monotonic", lambda: next(clock, 200.0))
    monkeypatch.setattr(osu_api.time, "sleep", sleeps.append)

    client = AppOsuAPIClient(client_id="123", client_secret="secret")
    mock_http = MagicMock()
    mock_http.post.return_value = _make_response(
        200, {"access_token": "tok_1", "expires_in": 3600}, url=osu_api.TOKEN_URL
    )
    mock_http.get.return_value = _make_response(200, {"id": 42})
    client._http = mock_http

    data1 = client.get("/beatmaps/lookup", params={"checksum": "abc"})
    data2 = client.get("/beatmaps/lookup", params={"checksum": "def"})

    assert data1 == {"id": 42}
    assert data2 == {"id": 42}
    assert mock_http.post.call_count == 1
    assert any(s > 0 for s in sleeps)


def test_get_refreshes_expired_token(monkeypatch):
    monkeypatch.setattr(osu_api.time, "monotonic", lambda: 5000.0)
    monkeypatch.setattr(osu_api.time, "sleep", lambda _: None)

    client = AppOsuAPIClient(client_id="123", client_secret="secret")
    client.access_token = "old_tok"
    client._expires_at = 4000.0
    mock_http = MagicMock()
    mock_http.post.return_value = _make_response(
        200, {"access_token": "new_tok", "expires_in": 3600}, url=osu_api.TOKEN_URL
    )
    mock_http.get.return_value = _make_response(200, {"ok": True})
    client._http = mock_http

    assert client.get("/beatmaps/1") == {"ok": True}
    assert client.access_token == "new_tok"
    assert mock_http.post.call_count == 1


def test_get_401_reauthenticates_and_retries(monkeypatch):
    monkeypatch.setattr(osu_api.time, "monotonic", lambda: 100.0)
    monkeypatch.setattr(osu_api.time, "sleep", lambda _: None)

    client = AppOsuAPIClient(client_id="123", client_secret="secret")
    client.access_token = "stale"
    client._expires_at = 9999.0
    mock_http = MagicMock()
    mock_http.post.return_value = _make_response(
        200, {"access_token": "refreshed", "expires_in": 3600}, url=osu_api.TOKEN_URL
    )
    mock_http.get.side_effect = [
        _make_response(401, {"error": "unauthorized"}),
        _make_response(200, {"id": 7}),
    ]
    client._http = mock_http

    assert client.get("/beatmaps/7") == {"id": 7}
    assert client.access_token == "refreshed"
    assert mock_http.post.call_count == 1
    assert mock_http.get.call_count == 2


def test_get_404_raises_not_found(monkeypatch):
    monkeypatch.setattr(osu_api.time, "monotonic", lambda: 100.0)
    monkeypatch.setattr(osu_api.time, "sleep", lambda _: None)

    client = AppOsuAPIClient(client_id="123", client_secret="secret")
    client.access_token = "tok"
    client._expires_at = 9999.0
    mock_http = MagicMock()
    mock_http.get.return_value = _make_response(404, {"error": "not found"})
    client._http = mock_http

    with pytest.raises(OsuAPINotFoundError, match="404 Not Found"):
        client.get("/beatmaps/missing")


def test_get_429_retries_with_and_without_retry_after(monkeypatch):
    sleeps = []
    monkeypatch.setattr(osu_api.time, "monotonic", lambda: 100.0)
    monkeypatch.setattr(osu_api.time, "sleep", sleeps.append)
    monkeypatch.setattr(osu_api._JITTER_RNG, "random", lambda: 0.5)

    client = AppOsuAPIClient(client_id="123", client_secret="secret")
    client.access_token = "tok"
    client._expires_at = 9999.0
    mock_http = MagicMock()
    mock_http.get.side_effect = [
        _make_response(429, headers={"Retry-After": "3.5"}),
        _make_response(429),
        _make_response(200, {"ok": True}),
    ]
    client._http = mock_http

    assert client.get("/beatmaps/1") == {"ok": True}
    assert 3.5 in sleeps
    # Second 429 is attempt=1 -> 2**1 + 0.5 = 2.5
    assert 2.5 in sleeps


def test_get_5xx_retries_then_raises_on_final_attempt(monkeypatch):
    sleeps = []
    monkeypatch.setattr(osu_api.time, "monotonic", lambda: 100.0)
    monkeypatch.setattr(osu_api.time, "sleep", sleeps.append)
    monkeypatch.setattr(osu_api._JITTER_RNG, "random", lambda: 0.25)

    client = AppOsuAPIClient(client_id="123", client_secret="secret")
    client.access_token = "tok"
    client._expires_at = 9999.0
    mock_http = MagicMock()
    mock_http.get.side_effect = [_make_response(503)] * osu_api.MAX_RETRIES
    client._http = mock_http

    with pytest.raises(httpx.HTTPStatusError):
        client.get("/beatmaps/1")
    assert mock_http.get.call_count == osu_api.MAX_RETRIES


def test_get_exhausted_retries_raises_runtime_error(monkeypatch):
    monkeypatch.setattr(osu_api.time, "monotonic", lambda: 100.0)
    monkeypatch.setattr(osu_api.time, "sleep", lambda _: None)

    client = AppOsuAPIClient(client_id="123", client_secret="secret")
    client.access_token = "tok"
    client._expires_at = 9999.0
    mock_http = MagicMock()
    mock_http.get.side_effect = [_make_response(429, headers={"Retry-After": "0.1"})] * osu_api.MAX_RETRIES
    client._http = mock_http

    with pytest.raises(RuntimeError, match="osu! API request failed after"):
        client.get("/beatmaps/1")
