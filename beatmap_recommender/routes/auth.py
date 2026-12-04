import logging
import os

import httpx
from fastapi import APIRouter, Cookie, HTTPException, Response
from fastapi.responses import RedirectResponse

from beatmap_recommender.api.osu_api_client import get_authenticated_user
from beatmap_recommender.auth.osu_oauth import (
    build_authorization_url,
    exchange_code_for_token,
    generate_state,
)
from beatmap_recommender.auth.store import (
    SESSION_EXPIRATION_SECONDS,
    consume_state,
    create_session,
    delete_session,
    store_state,
    store_tokens,
)
from beatmap_recommender.routes.common import API_PREFIX, require_player

logger = logging.getLogger(__name__)

SESSION_COOKIE_SECURE = os.getenv("SESSION_COOKIE_SECURE", "false").lower() == "true"

router = APIRouter(prefix=f"{API_PREFIX}/auth", tags=["Authentication"])


@router.get("/osu", summary="Log in with osu!")
async def osu_login():
    state = generate_state()
    store_state(state)
    return RedirectResponse(url=build_authorization_url(state), status_code=302)


@router.get("/osu/callback", summary="osu! OAuth callback")
async def osu_callback(
    code: str | None = None,
    state: str | None = None,
    error: str | None = None,
):
    if error:
        logger.warning("OAuth callback error: %r", error)
        raise HTTPException(status_code=400, detail=f"osu! authorization failed: {error}")

    if not code:
        logger.warning("OAuth callback: missing code")
        raise HTTPException(status_code=400, detail="Missing authorization code.")

    if not state:
        logger.warning("OAuth callback: missing state")
        raise HTTPException(status_code=400, detail="Missing OAuth state.")

    if not consume_state(state):
        logger.warning("OAuth callback: invalid or expired state")
        raise HTTPException(status_code=400, detail="Invalid or expired OAuth state.")

    logger.debug("OAuth callback: state accepted, exchanging authorization code")

    try:
        token_data = await exchange_code_for_token(code)
        user_data = await get_authenticated_user(token_data["access_token"])
        player_id = user_data["id"]
        session_id = create_session(player_id)
        store_tokens(
            session_id=session_id,
            player_id=player_id,
            access_token=token_data["access_token"],
            refresh_token=token_data["refresh_token"],
            expires_in=token_data["expires_in"],
        )

    except httpx.HTTPError as exc:
        raise HTTPException(status_code=502, detail="Failed to communicate with osu!.") from exc

    redirect_response = RedirectResponse(url="/", status_code=302)
    redirect_response.set_cookie(
        key="session_id",
        value=session_id,
        httponly=True,
        samesite="lax",
        # If the cookie fails in development (plain HTTP), set SESSION_COOKIE_SECURE to false.
        secure=SESSION_COOKIE_SECURE,
        max_age=SESSION_EXPIRATION_SECONDS,
    )

    return redirect_response


@router.get("/me", summary="Get the authenticated osu! player")
async def auth_me(session_id: str | None = Cookie(default=None)):
    return {"player_id": require_player(session_id)}


@router.post("/logout", summary="Log out of the application")
async def auth_logout(response: Response, session_id: str | None = Cookie(default=None)):
    if session_id:
        delete_session(session_id)

    response.delete_cookie(key="session_id")
    return {"message": "Logged out successfully."}
