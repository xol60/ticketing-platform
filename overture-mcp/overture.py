"""Calls the Overture API over HTTP. Knows nothing about MCP."""

import os
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

import httpx2

BASE_URL = os.environ.get("OVERTURE_URL", "http://localhost")
TIMEOUT_SECONDS = 10
# For stdio only: the buyer's OVERTURE_USER and OVERTURE_PASSWORD, as NAME=value
# lines. Git ignores this file.
ACCOUNT_FILE = Path(__file__).with_name(".env")
TICKETS_PER_PAGE = 200  # the most Overture returns in one page
MAX_TICKET_PAGES = 5

@dataclass(frozen=True)
class Session:
    """One person's login at Overture. The tokens stay out of logs."""

    user_id: str
    access_token: str = field(repr=False)
    refresh_token: str = field(repr=False)
    expires_at: int  # of the access token, in seconds since 1970


class OvertureError(Exception):
    """Overture gave no usable answer. The message is written for the AI model."""


class OvertureUnsure(OvertureError):
    """No clear answer. Overture may still have done what was asked."""


class LoginEnded(OvertureError):
    """Overture no longer accepts this person's session."""


own_session: Session | None = None  # the login of the account in .env


async def send(method: str, path: str, **options: Any) -> httpx2.Response:
    try:
        async with httpx2.AsyncClient(
            base_url=BASE_URL, timeout=TIMEOUT_SECONDS
        ) as http:
            return await http.request(method, path, **options)
    except httpx2.TimeoutException as error:
        raise OvertureUnsure(
            f"Overture did not answer within {TIMEOUT_SECONDS} seconds. "
            "It may be busy: try once more, then tell the user."
        ) from error
    except httpx2.ConnectError as error:
        raise OvertureError(
            "Overture cannot be reached, so it is probably not running. "
            "Do not retry: tell the user."
        ) from error
    except httpx2.TransportError as error:
        raise OvertureUnsure(
            "The connection to Overture broke before it answered."
        ) from error


def data_in(response: httpx2.Response) -> Any:
    try:
        body = response.json()
        succeeded = body["success"]
    except (ValueError, KeyError, TypeError) as error:
        raise OvertureUnsure(
            f"Overture sent an answer that cannot be read (HTTP {response.status_code})."
        ) from error

    # Overture sends some failures with HTTP 200, so the body decides, not the status.
    if not succeeded:
        reason = body.get("message") or f"HTTP {response.status_code}"
        if response.status_code >= 500:
            raise OvertureUnsure(f"Overture failed: {reason}")
        raise OvertureError(f"Overture refused the request: {reason}")
    return body.get("data")


async def get(path: str, **params: Any) -> Any:
    return data_in(await send("GET", path, params=params))


async def open_events() -> list[dict[str, Any]]:
    """Events whose status is OPEN, also those whose sales have not begun or are over."""
    return await get("/api/tickets/events")


async def events_on_sale() -> list[dict[str, Any]]:
    return [event for event in await open_events() if event["openForSales"]]


async def ticket(ticket_id: str) -> dict[str, Any]:
    """Any ticket, sold or not, with the name of its event."""
    return await get(f"/api/tickets/{ticket_id}")


async def search_event_ids(keyword: str) -> list[str]:
    """Best match first."""
    page = await get("/api/search/events", q=keyword, size=100)
    return [hit["id"] for hit in page["hits"]]


async def event_labels() -> dict[str, dict[str, list[str]]]:
    """Event id -> kind of label -> labels, each one approved by a person.

    Comes from agent-service, which can be off while the rest of Overture runs.
    """
    return await get("/api/agent/search/labels")


async def nearest_labels(text: str) -> list[dict[str, Any]]:
    """The labels closest in meaning to the text, found by comparing vectors.

    There always are some, even if none of them fits.
    """
    return await get("/api/agent/search/labels/nearest", text=text)


async def available_tickets(event_id: str) -> tuple[list[dict[str, Any]], int]:
    """Returns the tickets read, and how many are available in total."""
    tickets: list[dict[str, Any]] = []
    total = 0
    for number in range(MAX_TICKET_PAGES):
        page = await get(
            f"/api/tickets/events/{event_id}/tickets", page=number, size=TICKETS_PER_PAGE
        )
        tickets += page["tickets"]
        total = page["totalAvailable"]
        if len(page["tickets"]) < TICKETS_PER_PAGE:
            break
    return tickets, total


async def log_in(account: str, password: str) -> Session:
    login = {"emailOrUsername": account, "password": password}
    return session_in(await send("POST", "/api/auth/login", json=login))


async def renew(session: Session) -> Session:
    """Overture accepts each refresh token once, and answers with the next one."""
    cookie = {"Cookie": f"refresh_token={session.refresh_token}"}
    return session_in(await send("POST", "/api/auth/refresh", headers=cookie))


def session_in(response: httpx2.Response) -> Session:
    user = data_in(response)
    return Session(
        user_id=user["userId"],
        access_token=response.cookies["access_token"],
        refresh_token=response.cookies["refresh_token"],
        expires_at=int(time.time()) + user["accessTokenExpiresIn"],
    )


async def log_in_from_file() -> Session:
    try:
        lines = ACCOUNT_FILE.read_text(encoding="utf-8").splitlines()
        account = dict(line.split("=", 1) for line in lines if "=" in line)
        login = account["OVERTURE_USER"], account["OVERTURE_PASSWORD"]
    except (OSError, KeyError) as error:
        raise OvertureError(
            "No Overture account is set up, so orders are not possible. Tell the user "
            "to put OVERTURE_USER and OVERTURE_PASSWORD in overture-mcp/.env."
        ) from error
    return await log_in(*login)


async def as_buyer(
    session: Session | None, method: str, path: str, **options: Any
) -> Any:
    """Without a session, the buyer is the account in .env."""
    global own_session
    for is_last_try in (False, True):
        if session is None and own_session is None:
            own_session = await log_in_from_file()
        buyer = session or own_session
        login = {"Authorization": f"Bearer {buyer.access_token}"}
        options["headers"] = options.get("headers", {}) | login
        response = await send(method, path, **options)
        if response.status_code != 401 or is_last_try:
            break
        if session is not None:
            raise LoginEnded("Overture ended this login. Tell the user to log in again.")
        own_session = None
    return data_in(response)


async def place_order(
    session: Session | None, ticket_id: str, price: float, key: str
) -> dict[str, Any]:
    """The same key always gives the same order, however often it is sent."""
    return await as_buyer(
        session,
        "POST",
        "/api/orders",
        headers={"Idempotency-Key": key},
        json={"ticketId": ticket_id, "requestedPrice": price},
    )


async def my_orders(session: Session | None) -> list[dict[str, Any]]:
    """Every order of the buyer, in no particular order. Overture knows the buyer
    from the token, so nobody can ask for someone else's."""
    return await as_buyer(session, "GET", "/api/orders")


async def order(session: Session | None, order_id: str) -> dict[str, Any]:
    return await as_buyer(session, "GET", f"/api/orders/{order_id}")


async def answer_new_price(session: Session | None, order_id: str, accept: bool) -> None:
    action = "confirm-price" if accept else "cancel-price"
    await as_buyer(session, "POST", f"/api/orders/{order_id}/{action}")
