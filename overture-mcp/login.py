"""Login for the HTTP mode: each person uses their own Overture account.

The AI app is sent to our login page and gets tokens made here. It never sees
the password, nor the tokens that Overture gave us. Logins are kept in a LoginStore,
which run_http puts on disk, so a restart does not end them. The login page and its
one-time code live a few minutes at most, so they stay in memory.
"""

import html
import secrets
import time
from dataclasses import dataclass
from typing import Any

from mcp.server.auth.provider import (
    AccessToken,
    AuthorizationCode,
    AuthorizationParams,
    OAuthAuthorizationServerProvider,
    RefreshToken,
    RegistrationError,
    TokenError,
    construct_redirect_uri,
)
from mcp.shared.auth import OAuthClientInformationFull, OAuthToken
from starlette.requests import Request
from starlette.responses import HTMLResponse, RedirectResponse, Response

import overture
from store import LoginStore

PAGE_SECONDS = 600  # how long the login page may stay open
CODE_SECONDS = 60
REFRESH_SECONDS = 7 * 24 * 3600  # Overture ends a login after 7 unused days
EARLY_SECONDS = 30  # our token ends before Overture's, never after it
PAGE_HEADERS = {
    "Cache-Control": "no-store",
    # No scripts, and no other site may show this page inside its own.
    "Content-Security-Policy": "default-src 'none'; style-src 'unsafe-inline'; "
    "frame-ancestors 'none'",
}


@dataclass
class LoginAttempt:
    app: OAuthClientInformationFull
    params: AuthorizationParams
    expires_at: float


class BuyerCode(AuthorizationCode):
    session: overture.Session


class BuyerRefreshToken(RefreshToken):
    session: overture.Session


class BuyerToken(AccessToken):
    session: overture.Session


class OvertureLogin(
    OAuthAuthorizationServerProvider[BuyerCode, BuyerRefreshToken, BuyerToken]
):
    """The SDK serves /register, /authorize and /token, and calls these methods."""

    def __init__(self, server_url: str) -> None:
        self.server_url = server_url
        self.store = LoginStore.in_memory()  # run_http replaces it with one on disk
        self.attempts: dict[str, LoginAttempt] = {}
        self.codes: dict[str, BuyerCode] = {}

    # Step 1: the app introduces itself.

    async def register_client(self, app: OAuthClientInformationFull) -> None:
        # The code is sent to this address, so a foreign one would give away the login.
        for uri in app.redirect_uris or []:
            if uri.scheme != "http" or uri.host not in ("localhost", "127.0.0.1", "[::1]"):
                raise RegistrationError(
                    "invalid_redirect_uri", "Only apps on this computer can log in."
                )
        self.store.put_app(app.client_id, app.model_dump(mode="json"))

    async def get_client(self, client_id: str) -> OAuthClientInformationFull | None:
        data = self.store.app(client_id)
        return None if data is None else OAuthClientInformationFull.model_validate(data)

    # Step 2: the app opens the browser, and the person logs in on our page.

    async def authorize(
        self, app: OAuthClientInformationFull, params: AuthorizationParams
    ) -> str:
        self.forget_expired()
        attempt_id = secrets.token_urlsafe(32)
        self.attempts[attempt_id] = LoginAttempt(app, params, time.time() + PAGE_SECONDS)
        return f"{self.server_url}/login?attempt={attempt_id}"

    async def page(self, request: Request) -> Response:
        sent = request.query_params if request.method == "GET" else await request.form()
        attempt_id = str(sent.get("attempt"))
        self.forget_expired()
        attempt = self.attempts.get(attempt_id)
        if attempt is None:
            return show("This login has expired. Start again from your AI app.", 400)
        if request.method == "GET":
            return show_form(attempt_id, attempt)
        try:
            session = await overture.log_in(
                str(sent.get("account")), str(sent.get("password"))
            )
        except overture.OvertureError:
            return show_form(
                attempt_id,
                attempt,
                "Login failed. Check the account and password, and that Overture is running.",
            )

        self.attempts.pop(attempt_id, None)
        code = BuyerCode(
            code=secrets.token_urlsafe(32),
            client_id=attempt.app.client_id,
            scopes=attempt.params.scopes or [],
            expires_at=time.time() + CODE_SECONDS,
            code_challenge=attempt.params.code_challenge,
            redirect_uri=attempt.params.redirect_uri,
            redirect_uri_provided_explicitly=attempt.params.redirect_uri_provided_explicitly,
            session=session,
        )
        self.codes[code.code] = code
        back_to_app = construct_redirect_uri(
            str(code.redirect_uri), code=code.code, state=attempt.params.state
        )
        return RedirectResponse(back_to_app, status_code=303, headers=PAGE_HEADERS)

    # Step 3: the app exchanges the code for tokens. The SDK has checked the code first.

    async def load_authorization_code(
        self, app: OAuthClientInformationFull, code: str
    ) -> BuyerCode | None:
        return self.codes.get(code)

    async def exchange_authorization_code(
        self, app: OAuthClientInformationFull, code: BuyerCode
    ) -> OAuthToken:
        if self.codes.pop(code.code, None) is None:
            raise TokenError("invalid_grant", "This code was already used.")
        return self.new_tokens(code.client_id, code.scopes, code.session)

    # Step 4: the app sends the access token with every request.

    async def load_access_token(self, token: str) -> BuyerToken | None:
        data = self.store.token("access", token)
        return None if data is None else BuyerToken.model_validate(data | {"token": token})

    def forget(self, token: BuyerToken) -> None:
        """The app's next request gets a 401, which makes it ask for a new login."""
        self.store.drop(token.token)

    # Step 5: the access token runs out, and the app asks for a new one.

    async def load_refresh_token(
        self, app: OAuthClientInformationFull, token: str
    ) -> BuyerRefreshToken | None:
        data = self.store.token("refresh", token)
        if data is None:
            return None
        return BuyerRefreshToken.model_validate(data | {"token": token})

    async def exchange_refresh_token(
        self, app: OAuthClientInformationFull, old: BuyerRefreshToken, scopes: list[str]
    ) -> OAuthToken:
        try:
            session = await overture.renew(old.session)
        except overture.OvertureError as error:
            raise TokenError("invalid_grant", "Overture ended this login.") from error
        return self.new_tokens(old.client_id, scopes, session, replacing=old.token)

    def new_tokens(
        self,
        client_id: str,
        scopes: list[str],
        session: overture.Session,
        replacing: str | None = None,
    ) -> OAuthToken:
        self.forget_expired()
        shared: dict[str, Any] = {
            "client_id": client_id,
            "scopes": scopes,
            "subject": session.user_id,
            "session": session,
        }
        access = BuyerToken(
            token=secrets.token_urlsafe(32),
            expires_at=session.expires_at - EARLY_SECONDS,
            **shared,
        )
        refresh = BuyerRefreshToken(
            token=secrets.token_urlsafe(32),
            expires_at=int(time.time()) + REFRESH_SECONDS,
            **shared,
        )
        rows = [
            (kind, token.token, token.expires_at, data)
            for kind, token in (("access", access), ("refresh", refresh))
            for data in [token.model_dump(mode="json", exclude={"token"})]
        ]
        self.store.save(rows, replacing=replacing)
        return OAuthToken(
            access_token=access.token,
            refresh_token=refresh.token,
            expires_in=access.expires_at - int(time.time()),
        )

    def forget_expired(self) -> None:
        now = time.time()
        for store in (self.attempts, self.codes):
            for key in [key for key, entry in store.items() if entry.expires_at < now]:
                del store[key]
        self.store.forget_expired(now)


def show_form(attempt_id: str, attempt: LoginAttempt, problem: str = "") -> HTMLResponse:
    # The app chose its own name, so it may contain HTML, or pretend to be another app.
    name = html.escape(attempt.app.client_name or "An app without a name")
    back_to = html.escape(str(attempt.params.redirect_uri.host))
    return show(
        f"""<p><b>{name}</b> wants to use Overture as you. It will be able to find
        events, <b>buy tickets with your money</b> and see your orders. It does not get your
        password.</p>
        <p class="problem">{html.escape(problem)}</p>
        <form method="post" action="/login">
          <input type="hidden" name="attempt" value="{html.escape(attempt_id)}">
          <label>Email or username
            <input name="account" autocomplete="username" required autofocus></label>
          <label>Password
            <input name="password" type="password" autocomplete="current-password" required>
          </label>
          <button>Log in and allow</button>
        </form>
        <p class="small">You will be sent back to the app on {back_to}.
        Close this page if you did not start this.</p>""",
        401 if problem else 200,
    )


def show(content: str, status: int) -> HTMLResponse:
    page = f"""<!DOCTYPE html>
<html lang="en">
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Log in to Overture</title>
<style>
  :root {{ color-scheme: light dark; }}
  body {{ font: 16px/1.5 system-ui, sans-serif; max-width: 22rem; margin: 12vh auto; padding: 0 1rem; }}
  label {{ display: block; margin: 1rem 0; }}
  input, button {{ font: inherit; width: 100%; box-sizing: border-box; padding: .6rem; }}
  .problem {{ color: light-dark(#b00020, #ff8a80); }}
  .small {{ font-size: .85rem; opacity: .75; }}
</style>
<h1>Overture</h1>
{content}
"""
    return HTMLResponse(page, status, PAGE_HEADERS)
