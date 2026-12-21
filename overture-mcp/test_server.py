"""Calls the tools through a real MCP client, against a fake Overture.

    uv run python -m unittest
"""

import asyncio
import base64
import hashlib
import json
import logging
import os
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from contextlib import asynccontextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

import httpx2
from mcp import Client, StdioServerParameters
from mcp.client.oauth import BrowserAuth
from mcp.client.streamable_http import streamable_http_client

import overture
import server
from store import LoginStore

logging.disable(logging.CRITICAL)


def event(event_id, **changes):
    return {
        "eventId": event_id,
        "name": f"Event {event_id}",
        "openForSales": True,
        "ownerId": "private-owner-id",
        "primaryArtist": None,
        "venueName": "Arena",
        "venueCity": "Hà Nội",
        "eventDate": "2027-05-10T20:00:00Z",
        "category": "CONCERT",
        "shortDescription": "A show",
        "fullDescription": "A very long text",
    } | changes


def ticket(ticket_id, price, row="A"):
    return {
        "id": ticket_id,
        "section": "S1",
        "row": row,
        "seat": "1",
        "facePrice": price,
        "effectivePrice": price,
    }


class FakeOverture(BaseHTTPRequestHandler):
    events: list = []
    search_hits: list = []
    labels: dict | None = {}  # None: agent-service is off
    nearest: list | None = []  # None: the embedding model is off
    tickets: list = []
    ticket_info: dict = {}  # ticket id -> what /api/tickets/{id} answers
    broken_answer: tuple | None = None  # (status, body) sent for every request
    stuck = False
    finished = threading.Event()

    # Logins. Each one gets new tokens, which replace the buyer's older ones.
    logins = 0
    valid_login: dict = {}  # user id -> number of the login that counts
    login_seconds = 900

    orders: dict = {}  # order id -> order
    by_key: dict = {}  # (user id, Idempotency-Key) -> order id
    next_statuses: list = []  # what a new order turns into, one step per read
    refusal: str | None = None
    lose_next_answer = False
    reads_fail = False
    broken_after_order = False  # the order is created, but every answer is an error

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"] or 0)) or "{}")
        if self.path == "/api/auth/login":
            if body["password"] != "right=password":
                return self.reply(401, message="Invalid credentials")
            return self.new_login(f"{body['emailOrUsername']}-id")
        if self.path == "/api/auth/refresh":
            user = self.owner_of("refresh_token=refresh", self.headers["Cookie"])
            if not user:
                return self.reply(401, message="Refresh token is no longer valid")
            return self.new_login(user)
        user = self.owner_of("Bearer token", self.headers["Authorization"])
        if not user:
            return self.reply(401, message="Invalid or expired token")
        if self.refusal:
            return self.reply(409, message=self.refusal)
        if self.path == "/api/orders":
            order = self.place(user, body, self.headers["Idempotency-Key"])
            if self.lose_next_answer:
                type(self).lose_next_answer = False
                self.finished.wait(10)
                return None
            if self.broken_after_order:
                return self.reply(502, message="Upstream service error")
            return self.reply(201, order)
        _, _, _, order_id, action = self.path.split("/")
        last = {
            "confirm-price": {"status": "CONFIRMED", "finalPrice": 150},
            "cancel-price": {"status": "CANCELLED", "failureReason": "PRICE_REJECTED"},
        }[action]
        # Overture can show the old status for a moment after the answer.
        self.orders[order_id]["upcoming"] = [{"status": "PRICE_CHANGED"}, last]
        return self.reply(200, None)

    def new_login(self, user_id):
        type(self).logins += 1
        self.valid_login[user_id] = self.logins
        user = {"userId": user_id, "accessTokenExpiresIn": self.login_seconds}
        tokens = [f"access_token=token-{self.logins}", f"refresh_token=refresh-{self.logins}"]
        return self.reply(200, user, cookies=[f"{token}; HttpOnly" for token in tokens])

    def owner_of(self, kind, sent):
        for user, number in self.valid_login.items():
            if sent == f"{kind}-{number}":
                return user
        return None

    def place(self, user, body, key):
        if (user, key) not in self.by_key:
            self.by_key[user, key] = order_id = f"order-{len(self.orders) + 1}"
            self.orders[order_id] = {
                "id": order_id,
                "status": "PENDING",
                "upcoming": list(self.next_statuses),
                "userId": user,
                "createdAt": f"2026-12-21T10:00:{len(self.orders):02d}Z",
            } | body
        return self.orders[self.by_key[user, key]] | {"status": "PENDING"}

    def read_order(self, order_id):
        order = self.orders[order_id]
        if order["upcoming"]:
            order |= order["upcoming"].pop(0)
        return order

    def reply(self, status, data=None, message=None, cookies=()):
        self.send_response(status)
        for cookie in cookies:
            self.send_header("Set-Cookie", cookie)
        self.end_headers()
        answer = {"success": status < 400, "data": data, "message": message}
        self.wfile.write(json.dumps(answer).encode())

    def do_GET(self):
        url = urlsplit(self.path)
        if url.path == "/api/orders":
            user = self.owner_of("Bearer token", self.headers["Authorization"])
            if not user:
                return self.reply(401, message="Invalid or expired token")
            if self.reads_fail:
                return self.reply(502, message="Upstream service error")
            return self.reply(200, [o for o in self.orders.values() if o["userId"] == user])
        if url.path.startswith("/api/orders/"):
            user = self.owner_of("Bearer token", self.headers["Authorization"])
            if not user:
                return self.reply(401, message="Invalid or expired token")
            if self.reads_fail:
                return self.reply(502, message="Upstream service error")
            order_id = url.path.split("/")[3]
            if self.orders[order_id]["userId"] != user:
                return self.reply(404, message=f"Order not found: {order_id}")
            return self.reply(200, self.read_order(order_id))
        query = {name: values[0] for name, values in parse_qs(url.query).items()}
        if self.stuck:
            self.finished.wait(10)
            return
        if url.path == "/api/agent/search/labels" and self.labels is None:
            return self.reply(502, message="Upstream service error")
        if url.path == "/api/agent/search/labels/nearest" and self.nearest is None:
            return self.reply(500, message="Internal server error")
        ticket_id = url.path.removeprefix("/api/tickets/")
        if ticket_id != url.path and "/" not in ticket_id and ticket_id != "events":
            if ticket_id not in self.ticket_info:
                return self.reply(404, message=f"Ticket not found: {ticket_id}")
            return self.reply(200, self.ticket_info[ticket_id])
        if self.broken_answer:
            status, body = self.broken_answer
        else:
            status, body = 200, json.dumps(
                {"success": True, "data": self.data(url.path, query)}
            )
        self.send_response(status)
        self.end_headers()
        self.wfile.write(body.encode())

    def data(self, path, query):
        if path == "/api/tickets/events":
            return self.events
        if path == "/api/search/events":
            return {"hits": [{"id": event_id} for event_id in self.search_hits]}
        if path == "/api/agent/search/labels":
            return self.labels
        if path == "/api/agent/search/labels/nearest":
            self.asked.append(query["text"])
            return self.nearest
        start = int(query["page"]) * int(query["size"])
        return {
            "totalAvailable": len(self.tickets),
            "tickets": self.tickets[start : start + int(query["size"])],
        }

    def log_message(self, *args):
        pass


class ToolTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        fresh = {"finished": threading.Event(), "orders": {}, "by_key": {}, "valid_login": {}}
        fresh["asked"] = []  # texts sent to the embedding model
        self.fake = type("Fake", (FakeOverture,), fresh)
        self.http = ThreadingHTTPServer(("127.0.0.1", 0), self.fake)
        threading.Thread(target=self.http.serve_forever, args=(0.01,)).start()
        self.addCleanup(self.stop)

        old_url = overture.BASE_URL
        overture.BASE_URL = f"http://127.0.0.1:{self.http.server_port}"
        self.addCleanup(setattr, overture, "BASE_URL", old_url)

    def stop(self):
        self.fake.finished.set()
        self.http.shutdown()
        self.http.server_close()

    async def call(self, tool, **arguments):
        async with Client(server.mcp) as client:
            return await client.call_tool(tool, arguments)

    async def data(self, tool, **arguments):
        result = await self.call(tool, **arguments)
        self.assertFalse(result.is_error, result.content)
        return result.structured_content

    async def error(self, tool, **arguments):
        result = await self.call(tool, **arguments)
        self.assertTrue(result.is_error)
        return result.content[0].text


class FindEventsTest(ToolTest):
    async def ids(self, **arguments):
        found = await self.data("find_events", **arguments)
        return [item["event_id"] for item in found["events"]]

    async def test_hides_events_outside_their_sales_window(self):
        self.fake.events = [event("a"), event("b", openForSales=False)]
        self.assertEqual(await self.ids(), ["a"])

    async def test_filters_combine(self):
        self.fake.events = [
            event("match"),
            event("other-category", category="SPORTS"),
            event("other-city", venueCity="London"),
            event("no-city", venueCity=None),
            event("too-early", eventDate="2027-05-09T20:00:00Z"),
            event("too-late", eventDate="2027-05-11T20:00:00Z"),
        ]
        found = await self.ids(
            category="CONCERT", city="hanoi", date_from="2027-05-10", date_to="2027-05-10"
        )
        self.assertEqual(found, ["match"])

    async def test_keyword_keeps_the_search_order(self):
        self.fake.events = [event("a"), event("b"), event("c")]
        self.fake.search_hits = ["c", "no-longer-on-sale", "a"]
        self.assertEqual(await self.ids(keyword="show"), ["c", "a"])

    async def test_unknown_city_lists_the_real_ones(self):
        self.fake.events = [event("a")]
        found = await self.data("find_events", city="Saigon")
        self.assertIn("Hà Nội", found["note"])

    def use_labels(self):
        lively, calm = {"atmosphere": ["high-energy-crowd"]}, {"atmosphere": ["calm-and-unhurried"]}
        music, race = {"format": ["live-music-concert"]}, {"format": ["motorsport-race"]}
        self.fake.labels = {
            "concert": lively | music,
            "london": lively | music,
            "recital": calm | music,
            "race": lively | race,
            "no-mood": music,
        }
        names = ("concert", "london", "recital", "race", "no-mood", "no-labels")
        self.fake.events = [event(name) for name in names]
        self.fake.events[1]["venueCity"] = "London"

    async def test_filters_by_a_label(self):
        self.use_labels()
        found = await self.data(
            "find_events", city="hanoi", labels=["high-energy-crowd"], label_fit="exact"
        )
        self.assertEqual([item["event_id"] for item in found["events"]], ["concert", "race"])
        self.assertEqual(found["events"][0]["labels"], self.fake.labels["concert"])
        self.assertIn("2 more events", found["note"])  # no-mood and no-labels
        self.assertIsNone(found["warning"])
        self.assertEqual({item["label_fit"] for item in found["events"]}, {"exact"})

    async def test_an_event_needs_every_label(self):
        self.use_labels()
        both = ["high-energy-crowd", "live-music-concert"]
        found = await self.data("find_events", city="hanoi", labels=both, label_fit="exact")
        self.assertEqual([item["event_id"] for item in found["events"]], ["concert"])
        # "race" is known to be no concert, so only the other two may still fit.
        self.assertIn("2 more events", found["note"])

    async def test_refuses_a_label_that_the_model_made_up(self):
        self.use_labels()
        mixed = ["high-energy-crowd", "romantic"]
        message = await self.error("find_events", labels=mixed, label_fit="exact")
        self.assertIn("'romantic'", message)
        self.assertIn("find_labels", message)

    async def test_works_without_labels_while_agent_service_is_off(self):
        self.fake.events = [event("a")]
        self.fake.labels = None
        self.assertEqual(await self.ids(), ["a"])

    async def test_never_pretends_to_have_filtered_by_a_label(self):
        self.use_labels()
        self.fake.labels = None
        message = await self.error(
            "find_events", labels=["high-energy-crowd"], label_fit="exact"
        )
        self.assertIn("without labels", message)

    async def test_the_model_must_say_how_well_a_label_fits(self):
        self.use_labels()
        message = await self.error("find_events", labels=["calm-and-unhurried"])
        self.assertIn("label_fit", message)

    async def test_a_label_that_is_only_close_comes_with_a_warning(self):
        self.use_labels()
        found = await self.data(
            "find_events", labels=["calm-and-unhurried"], label_fit="closest"
        )
        self.assertEqual([item["event_id"] for item in found["events"]], ["recital"])
        self.assertEqual(next(iter(found)), "warning")  # before the events
        self.assertIn("no label for what they asked", found["warning"])
        self.assertIn("your own suggestion", found["warning"])
        self.assertEqual(found["events"][0]["label_fit"], "closest")

    async def test_does_not_leak_other_fields(self):
        self.fake.events = [event("a")]
        result = await self.call("find_events")
        self.assertNotIn("private-owner-id", str(result))
        self.assertNotIn("A very long text", str(result))


class FindLabelsTest(ToolTest):
    async def test_offers_candidates_and_lets_the_model_choose(self):
        self.fake.nearest = [
            {"label": "stadium-crowd", "meaning": "Tens of thousands of people.", "score": 0.5551},
            {"label": "high-energy-crowd", "meaning": "Loud and fast.", "score": 0.52},
        ]
        found = await self.data("find_labels", wish="sôi động")
        self.assertEqual(self.fake.asked, ["sôi động"])
        self.assertEqual(
            found["candidates"], [self.fake.nearest[0] | {"score": 0.555}, self.fake.nearest[1]]
        )
        self.assertIn("label_fit 'closest'", found["next_step"])

    async def test_says_what_to_do_while_the_model_is_off(self):
        self.fake.nearest = None
        self.assertIn("without labels", await self.error("find_labels", wish="lively"))


class EventTicketsTest(ToolTest):
    def setUp(self):
        super().setUp()
        self.fake.events = [event("a")]

    async def test_cheapest_first_within_the_price_limit(self):
        self.fake.tickets = [ticket("x", 300), ticket("y", 100, row=None), ticket("z", 200)]
        found = await self.data("get_event_tickets", event_id="a", max_price=200)
        self.assertEqual([t["ticket_id"] for t in found["tickets"]], ["y", "z"])
        self.assertEqual(found["total_available"], 3)

    async def test_finds_the_cheapest_ticket_on_a_later_page(self):
        self.fake.tickets = [ticket(str(n), 1000 - n) for n in range(450)]
        found = await self.data("get_event_tickets", event_id="a", limit=1)
        self.assertEqual(found["tickets"][0]["ticket_id"], "449")
        self.assertIsNone(found["note"])

    async def test_says_when_it_did_not_check_every_ticket(self):
        self.fake.tickets = [ticket(str(n), 100) for n in range(1200)]
        found = await self.data("get_event_tickets", event_id="a")
        self.assertIn("1000 of 1200", found["note"])

    async def test_unknown_event_is_an_error_not_sold_out(self):
        self.assertIn("find_events", await self.error("get_event_tickets", event_id="nope"))


class OvertureFailureTest(ToolTest):
    async def test_not_running(self):
        overture.BASE_URL = "http://127.0.0.1:9"
        self.assertIn("cannot be reached", await self.error("find_events"))

    async def test_too_slow(self):
        self.fake.stuck = True
        old_timeout = getattr(overture, "TIMEOUT_SECONDS", None)
        overture.TIMEOUT_SECONDS = 0.2
        self.addCleanup(setattr, overture, "TIMEOUT_SECONDS", old_timeout)
        self.assertIn("did not answer within", await self.error("find_events"))

    async def test_answer_is_not_json(self):
        self.fake.broken_answer = (502, "<html>502 Bad Gateway</html>")
        self.assertIn("HTTP 502", await self.error("find_events"))

    async def test_passes_on_the_reason_for_a_refusal(self):
        self.fake.broken_answer = (429, '{"success": false, "message": "Rate limit exceeded"}')
        self.assertIn("Rate limit exceeded", await self.error("find_events"))


class OrderTest(ToolTest):
    BUY = {"ticket_id": "t1", "expected_price": 120.5}

    def setUp(self):
        super().setUp()
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.account = Path(folder.name) / ".env"
        self.account.write_text("OVERTURE_USER=tester\nOVERTURE_PASSWORD=right=password\n")
        self.replace(overture, "ACCOUNT_FILE", self.account)
        self.replace(overture, "own_session", None)
        self.replace(server, "POLL_SECONDS", 0.01)
        self.replace(server, "ORDER_WAIT_SECONDS", 0.5)
        self.replace(server, "order_keys", {})
        self.replace(server, "order_times", {})
        self.fake.next_statuses = [
            {"status": "PENDING"},
            {"status": "CONFIRMED", "finalPrice": 120.5},
        ]

    def replace(self, module, name, value):
        self.addCleanup(setattr, module, name, getattr(module, name, None))
        setattr(module, name, value)

    async def test_waits_until_the_order_is_paid(self):
        order = await self.data("place_order", **self.BUY)
        self.assertEqual((order["status"], order["paid_price"]), ("CONFIRMED", 120.5))
        self.assertEqual(self.fake.orders["order-1"]["requestedPrice"], 120.5)

    async def test_same_call_twice_is_one_order(self):
        first = await self.data("place_order", **self.BUY)
        second = await self.data("place_order", **self.BUY)
        self.assertEqual(first["order_id"], second["order_id"])
        self.assertEqual(len(self.fake.orders), 1)

    async def test_retry_after_a_lost_answer_finds_the_first_order(self):
        self.fake.lose_next_answer = True
        self.replace(overture, "TIMEOUT_SECONDS", 0.2)
        self.assertIn("will not buy twice", await self.error("place_order", **self.BUY))
        self.assertEqual(len(self.fake.orders), 1)

        order = await self.data("place_order", **self.BUY)
        self.assertEqual((order["order_id"], order["status"]), ("order-1", "CONFIRMED"))
        self.assertEqual(len(self.fake.orders), 1)

    async def test_server_error_does_not_mean_nothing_was_ordered(self):
        self.fake.broken_after_order = True
        message = await self.error("place_order", **self.BUY)
        self.assertIn("may exist", message)
        self.assertNotIn("Nothing was ordered", message)

    async def test_order_is_reported_even_if_its_progress_cannot_be_read(self):
        self.fake.reads_fail = True
        order = await self.data("place_order", **self.BUY)
        self.assertEqual((order["order_id"], order["status"]), ("order-1", "PENDING"))

    async def test_failed_order_can_be_placed_again(self):
        self.fake.next_statuses = [{"status": "FAILED", "failureReason": "PAYMENT_FAILED"}]
        failed = await self.data("place_order", **self.BUY)
        self.assertEqual((failed["status"], failed["reason"]), ("FAILED", "PAYMENT_FAILED"))
        await self.data("place_order", **self.BUY)
        self.assertEqual(len(self.fake.orders), 2)

    async def test_stops_a_model_that_keeps_buying(self):
        self.replace(server, "MAX_ORDERS_PER_HOUR", 2)
        third = {"ticket_id": "t3", "expected_price": 120.5}
        for ticket_id in ("t1", "t2", "t1"):  # repeating a call is not a new order
            await self.data("place_order", ticket_id=ticket_id, expected_price=120.5)
        self.assertIn("nothing was ordered", await self.error("place_order", **third))
        self.assertEqual(len(self.fake.orders), 2)

        # An hour later.
        server.order_times[None] = [placed - 3600 for placed in server.order_times[None]]
        self.assertEqual((await self.data("place_order", **third))["order_id"], "order-3")

    async def test_says_when_the_order_is_still_being_processed(self):
        self.fake.next_statuses = []
        self.replace(server, "ORDER_WAIT_SECONDS", 0.05)
        order = await self.data("place_order", **self.BUY)
        self.assertEqual(order["status"], "PENDING")
        self.assertIn("get_order", order["next_step"])

    async def test_new_price_waits_for_the_buyer(self):
        self.fake.next_statuses = [{"status": "PRICE_CHANGED", "pendingPrice": 150}]
        order = await self.data("place_order", **self.BUY)
        self.assertEqual((order["status"], order["new_price"]), ("PRICE_CHANGED", 150))
        self.assertIsNone(order["paid_price"])

        accepted = await self.data("respond_price_change", order_id="order-1", accept=True)
        self.assertEqual((accepted["status"], accepted["paid_price"]), ("CONFIRMED", 150))

    async def test_declining_a_new_price_pays_nothing(self):
        self.fake.next_statuses = [{"status": "PRICE_CHANGED", "pendingPrice": 150}]
        await self.data("place_order", **self.BUY)
        declined = await self.data("respond_price_change", order_id="order-1", accept=False)
        self.assertEqual((declined["status"], declined["paid_price"]), ("CANCELLED", None))

    async def test_logs_in_again_when_the_token_has_expired(self):
        await self.data("place_order", **self.BUY)
        self.fake.valid_login.clear()
        order = await self.data("place_order", **self.BUY)
        self.assertEqual((order["order_id"], order["status"]), ("order-1", "CONFIRMED"))
        self.assertEqual(self.fake.logins, 2)

    async def test_never_uses_the_account_in_the_file_over_http(self):
        self.replace(server, "over_http", True)
        self.assertIn("did nothing", await self.error("place_order", **self.BUY))
        self.assertIn("did nothing", await self.error("get_order", order_id="order-1"))
        self.assertIn("did nothing", await self.error("list_my_orders"))
        self.assertEqual(self.fake.logins, 0)

    async def test_wrong_password_is_reported_but_not_repeated(self):
        self.account.write_text("OVERTURE_USER=tester\nOVERTURE_PASSWORD=wrong-secret\n")
        message = await self.error("place_order", **self.BUY)
        self.assertIn("Invalid credentials", message)
        self.assertNotIn("wrong-secret", message)

    async def test_without_an_account_only_ordering_stops_working(self):
        self.account.unlink()
        self.assertIn("OVERTURE_USER", await self.error("place_order", **self.BUY))
        self.assertEqual((await self.data("find_events"))["total_found"], 0)

    async def test_refusal_warns_against_buying_another_ticket(self):
        self.fake.refusal = "Ticket t1 is already reserved or sold"
        message = await self.error("place_order", **self.BUY)
        self.assertIn("already reserved or sold", message)
        self.assertIn("Ask the user", message)

    async def test_does_not_leak_the_user_id(self):
        self.assertNotIn("tester-id", str(await self.call("place_order", **self.BUY)))

    # The user's own orders.

    def bought(self, order_id, status, created, ticket_id="t1", **more):
        self.fake.orders[order_id] = {
            "id": order_id,
            "userId": "tester-id",
            "ticketId": ticket_id,
            "status": status,
            "requestedPrice": 100,
            "createdAt": created,
            "paymentReference": "pay-secret",
            "sagaId": "saga-secret",
            "upcoming": [],
        } | more

    def use_my_orders(self):
        # Overture sends them in no particular order, and times with 0 to 9 decimals:
        # as text, .4Z would come after .409667Z.
        self.bought("old", "CONFIRMED", "2026-12-01T10:00:00Z", finalPrice=95)
        self.bought("gave-up", "CANCELLED", "2026-12-03T10:00:00.4Z")
        self.bought("new", "CONFIRMED", "2026-12-03T10:00:00.409667Z", "t2", finalPrice=100)
        self.bought("not-mine", "CONFIRMED", "2026-12-04T10:00:00Z", userId="someone-else")
        self.fake.ticket_info = {
            "t1": {"eventId": "a", "eventName": "Event a", "section": "Economy", "row": "A",
                   "seat": "1"},
            "t2": {"eventId": "over", "eventName": "Old show", "section": None, "row": None,
                   "seat": "7"},
        }
        self.fake.events = [event("a", openForSales=False)]  # sales over, show not yet

    async def test_lists_the_tickets_the_user_owns_newest_first(self):
        self.use_my_orders()
        mine = await self.data("list_my_orders")
        self.assertEqual([order["order_id"] for order in mine["orders"]], ["new", "old"])
        self.assertEqual(mine["orders_by_status"], {"CONFIRMED": 2, "CANCELLED": 1})
        new, old = mine["orders"]
        self.assertEqual((old["event_name"], old["seat"]), ("Event a", "Economy, row A, seat 1"))
        self.assertEqual((old["paid_price"], old["event_date"]), (95, "2027-05-10"))
        self.assertEqual((new["seat"], new["event_date"]), ("seat 7", None))

    async def test_lists_every_order_when_asked(self):
        self.use_my_orders()
        mine = await self.data("list_my_orders", status="ALL", limit=2)
        self.assertEqual([order["order_id"] for order in mine["orders"]], ["new", "gave-up"])
        self.assertEqual(mine["total_matching"], 3)
        self.assertIsNone(mine["orders"][1]["paid_price"])

    async def test_lists_orders_even_if_their_tickets_cannot_be_read(self):
        self.use_my_orders()
        self.fake.ticket_info = {}
        mine = await self.data("list_my_orders")
        self.assertEqual([order["event_name"] for order in mine["orders"]], [None, None])
        self.assertIn("2 orders", mine["note"])

    async def test_order_list_does_not_leak_other_fields(self):
        self.use_my_orders()
        listed = str(await self.call("list_my_orders", status="ALL"))
        for secret in ("tester-id", "pay-secret", "saga-secret"):
            self.assertNotIn(secret, listed)


class GuideAndPromptTest(unittest.IsolatedAsyncioTestCase):
    async def test_guide_is_listed_and_readable(self):
        async with Client(server.mcp) as client:
            listed = (await client.list_resources()).resources
            guide = await client.read_resource(str(listed[0].uri))
        self.assertEqual([str(r.uri) for r in listed], ["overture://buying-guide"])
        self.assertIn("charges the buyer at once", guide.contents[0].text)

    async def test_prompt_names_only_tools_that_exist(self):
        async with Client(server.mcp) as client:
            tools = {tool.name for tool in (await client.list_tools()).tools}
            prompt = await client.get_prompt("suggest_tickets")
        named = set(re.findall(r"[a-z]+_events|get_\w+", prompt.messages[0].content.text))
        self.assertEqual(named, {"find_events", "get_event_tickets"})
        self.assertLessEqual(named, tools)


class StdioTest(unittest.IsolatedAsyncioTestCase):
    async def test_marks_the_tools_that_change_something(self):
        script = str(Path(server.__file__))
        async with Client(StdioServerParameters(command=sys.executable, args=[script])) as client:
            tools = (await client.list_tools()).tools
        read_only = {t.name: t.annotations.read_only_hint for t in tools}
        self.assertEqual(
            read_only,
            {
                "find_labels": True,
                "find_events": True,
                "get_event_tickets": True,
                "place_order": False,
                "get_order": True,
                "list_my_orders": True,
                "respond_price_change": False,
            },
        )


class HttpTest(ToolTest):
    BACK_TO_APP = "http://127.0.0.1:9/back"

    def setUp(self):
        super().setUp()
        with socket.create_server(("127.0.0.1", 0)) as free:
            self.port = free.getsockname()[1]
        self.server = f"http://127.0.0.1:{self.port}"
        self.logins = Path(tempfile.mkdtemp()) / "logins.db"
        self.addCleanup(shutil.rmtree, self.logins.parent)
        self.start_server()

    def launch(self):
        process = subprocess.Popen(
            [sys.executable, server.__file__, "--http"],
            env=os.environ
            | {
                "OVERTURE_MCP_PORT": str(self.port),
                "OVERTURE_URL": overture.BASE_URL,
                "OVERTURE_MCP_LOGINS": str(self.logins),
            },
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
            text=True,
        )
        self.addCleanup(process.stderr.close)
        self.addCleanup(process.wait)
        self.addCleanup(process.terminate)
        return process

    def start_server(self):
        self.process = self.launch()
        started = any("running on" in line for line in self.process.stderr)
        self.assertTrue(started, "the server stopped before it was ready")

    def stop_server(self):
        self.process.terminate()
        self.process.wait()

    # The login, one step at a time, the way an app and a browser do it.

    def register(self, **changes):
        app = {
            "client_name": "Test app",
            "redirect_uris": [self.BACK_TO_APP],
            "token_endpoint_auth_method": "none",
        } | changes
        return httpx2.post(f"{self.server}/register", json=app)

    def open_login_page(self, app):
        secret = "s" * 43
        hashed = base64.urlsafe_b64encode(hashlib.sha256(secret.encode()).digest())
        return httpx2.get(
            f"{self.server}/authorize",
            params={
                "client_id": app["client_id"],
                "response_type": "code",
                "redirect_uri": self.BACK_TO_APP,
                "code_challenge": hashed.decode().rstrip("="),
                "code_challenge_method": "S256",
                "state": "from-the-app",
            },
            follow_redirects=True,
        )

    def submit(self, page, password="right=password"):
        attempt = re.search(r'name="attempt" value="([^"]+)"', page.text)[1]
        form = {"attempt": attempt, "account": "tester", "password": password}
        return httpx2.post(f"{self.server}/login", data=form)

    def code_in(self, answer):
        self.assertEqual(answer.status_code, 303)
        self.assertTrue(answer.headers["location"].startswith(self.BACK_TO_APP))
        sent = parse_qs(urlsplit(answer.headers["location"]).query)
        self.assertEqual(sent["state"], ["from-the-app"])
        return sent["code"][0]

    def get_tokens(self, app, secret="s" * 43, **grant):
        if "code" in grant:
            grant |= {"redirect_uri": self.BACK_TO_APP, "code_verifier": secret}
        form = {"client_id": app["client_id"]} | grant
        return httpx2.post(f"{self.server}/token", data=form)

    def log_in(self):
        app = self.register().json()
        code = self.code_in(self.submit(self.open_login_page(app)))
        tokens = self.get_tokens(app, grant_type="authorization_code", code=code)
        return app, tokens.json()

    def status_with(self, token, **headers):
        """400 means that the request got past the login and the web page checks."""
        headers["Authorization"] = f"Bearer {token}"
        return httpx2.post(f"{self.server}/mcp", json={}, headers=headers).status_code

    @asynccontextmanager
    async def app_of(self, account, mode="auto"):
        """An AI app with a real MCP client, whose user logs in with this account."""

        async def browser(url):
            async with httpx2.AsyncClient(follow_redirects=True) as http:
                page = await http.get(url)
                attempt = re.search(r'name="attempt" value="([^"]+)"', page.text)[1]
                form = {"attempt": attempt, "account": account, "password": "right=password"}
                await http.post(f"{self.server}/login", data=form)

        auth = BrowserAuth("Test", open_url=browser)
        # The client waits for the browser, so a broken login would hang the test.
        async with asyncio.timeout(10), httpx2.AsyncClient(auth=auth) as http:
            transport = streamable_http_client(f"{self.server}/mcp", http_client=http)
            async with Client(transport, mode=mode) as client:
                yield client

    async def test_each_person_buys_with_their_own_login(self):
        self.fake.events = [event("a")]
        self.fake.next_statuses = [{"status": "CONFIRMED", "finalPrice": 120.5}]
        async with self.app_of("ann") as ann, self.app_of("bob", mode="legacy") as bob:
            self.assertEqual((await ann.call_tool("find_events", {})).is_error, False)
            for app, order_id in ((ann, "order-1"), (bob, "order-2")):
                order = await app.call_tool("place_order", OrderTest.BUY)
                self.assertEqual(order.structured_content["order_id"], order_id)
                self.assertEqual(order.structured_content["status"], "CONFIRMED")
            foreign = await bob.call_tool("get_order", {"order_id": "order-1"})
        self.assertIn("Order not found", foreign.content[0].text)
        buyers = [order["userId"] for order in self.fake.orders.values()]
        self.assertEqual(buyers, ["ann-id", "bob-id"])

    async def test_each_person_lists_only_their_own_orders(self):
        self.fake.next_statuses = [{"status": "CONFIRMED", "finalPrice": 120.5}]
        async with self.app_of("ann") as ann, self.app_of("bob") as bob:
            await ann.call_tool("place_order", OrderTest.BUY)
            ann_has = (await ann.call_tool("list_my_orders", {})).structured_content
            bob_has = (await bob.call_tool("list_my_orders", {})).structured_content
        self.assertEqual([order["order_id"] for order in ann_has["orders"]], ["order-1"])
        self.assertEqual((bob_has["orders"], bob_has["orders_by_status"]), ([], {}))

    async def test_one_persons_failed_order_does_not_repeat_anothers(self):
        async with self.app_of("ann") as ann, self.app_of("bob") as bob:
            self.fake.next_statuses = [{"status": "CONFIRMED", "finalPrice": 120.5}]
            first = await ann.call_tool("place_order", OrderTest.BUY)
            self.fake.next_statuses = [{"status": "FAILED"}]
            await bob.call_tool("place_order", OrderTest.BUY)
            again = await ann.call_tool("place_order", OrderTest.BUY)
        self.assertEqual(first.structured_content, again.structured_content)
        self.assertEqual(len(self.fake.orders), 2)

    async def test_order_limit_is_per_person_not_per_login(self):
        self.fake.next_statuses = [{"status": "CONFIRMED", "finalPrice": 120.5}]

        async def buy(app, ticket_id):
            order = {"ticket_id": ticket_id, "expected_price": 120.5}
            return await app.call_tool("place_order", order)

        async with self.app_of("ann") as ann, self.app_of("bob") as bob:
            for number in range(server.MAX_ORDERS_PER_HOUR):
                self.assertFalse((await buy(ann, f"t{number}")).is_error)
            self.assertTrue((await buy(ann, "one-more")).is_error)
            self.assertFalse((await buy(bob, "for-bob")).is_error)
        async with self.app_of("ann") as ann_again:
            self.assertTrue((await buy(ann_again, "one-more")).is_error)

    async def test_asks_for_a_new_login_when_overture_ended_the_old_one(self):
        self.fake.next_statuses = [{"status": "CONFIRMED", "finalPrice": 120.5}]
        for mode in ("auto", "legacy"):
            with self.subTest(mode):
                async with self.app_of(mode, mode=mode) as app:
                    await app.call_tool("place_order", OrderTest.BUY)
                    self.fake.valid_login.clear()
                    ended = await app.call_tool("place_order", OrderTest.BUY)
                    self.assertIn("log in again", ended.content[0].text)
                    order = await app.call_tool("place_order", OrderTest.BUY)
                    self.assertFalse(order.is_error, order.content)
        self.assertEqual(len(self.fake.orders), 2)

    def test_nothing_works_without_a_login(self):
        answer = httpx2.post(f"{self.server}/mcp", json={})
        self.assertEqual(answer.status_code, 401)
        self.assertIn("/.well-known/", answer.headers["www-authenticate"])
        self.assertEqual(self.status_with("made-up"), 401)

    def test_wrong_password_can_be_corrected(self):
        page = self.open_login_page(self.register().json())
        refused = self.submit(page, "wrong")
        self.assertEqual(refused.status_code, 401)
        self.assertNotIn("wrong", refused.text)
        self.code_in(self.submit(refused))

    def test_a_login_page_and_a_code_work_once(self):
        app = self.register().json()
        page = self.open_login_page(app)
        grant = {"grant_type": "authorization_code", "code": self.code_in(self.submit(page))}
        self.assertEqual(self.submit(page).status_code, 400)
        self.assertEqual(self.get_tokens(app, secret="x" * 43, **grant).status_code, 400)
        self.assertEqual(self.get_tokens(app, **grant).status_code, 200)
        self.assertEqual(self.get_tokens(app, **grant).status_code, 400)

    def test_tokens_are_ours_and_can_be_renewed(self):
        app, first = self.log_in()
        self.assertNotIn("token-1", str(first))
        self.assertEqual(self.status_with(first["access_token"]), 400)

        grant = {"grant_type": "refresh_token", "refresh_token": first["refresh_token"]}
        second = self.get_tokens(app, **grant).json()
        self.assertEqual(self.status_with(second["access_token"]), 400)

        # Overture may accept a used refresh token again; we do not.
        self.fake.valid_login["tester-id"] = 1
        self.assertEqual(self.get_tokens(app, **grant).status_code, 400)

        self.fake.valid_login.clear()  # the person logged out at Overture
        grant["refresh_token"] = second["refresh_token"]
        self.assertEqual(self.get_tokens(app, **grant).json()["error"], "invalid_grant")

    # Logins kept on disk.

    def renew(self, app, tokens):
        grant = {"grant_type": "refresh_token", "refresh_token": tokens["refresh_token"]}
        return self.get_tokens(app, **grant)

    def test_a_restart_keeps_the_login(self):
        app, tokens = self.log_in()
        self.stop_server()
        self.start_server()
        self.assertEqual(self.status_with(tokens["access_token"]), 400)
        renewed = self.renew(app, tokens)
        self.assertEqual(renewed.status_code, 200, renewed.text)
        self.assertEqual(self.status_with(renewed.json()["access_token"]), 400)
        self.assertEqual(self.renew(app, tokens).status_code, 400)  # used once, also on disk

    async def test_an_app_that_stays_open_keeps_working_after_a_restart(self):
        # Claude Code keeps its MCP session id, and does not ask for a new one by itself.
        self.fake.events = [event("a")]
        async with self.app_of("ann", mode="legacy") as app:
            self.assertFalse((await app.call_tool("find_events", {})).is_error)
            self.stop_server()
            self.start_server()
            again = await app.call_tool("find_events", {})
        self.assertFalse(again.is_error, again.content)
        self.assertEqual(again.structured_content["total_found"], 1)

    def test_the_files_hold_no_token_that_works(self):
        _, tokens = self.log_in()
        files = list(self.logins.parent.iterdir())
        self.assertEqual({path.name for path in files}, {"logins.db", "logins.key"})
        saved = b"".join(path.read_bytes() for path in files)
        # Ours, then the ones the fake Overture gave for the first login.
        for secret in (tokens["access_token"], tokens["refresh_token"], "token-1", "refresh-1"):
            self.assertNotIn(secret.encode(), saved)
        for path in files:
            self.assertEqual(path.stat().st_mode & 0o777, 0o600, path.name)

    def test_without_the_key_everyone_logs_in_again(self):
        app, tokens = self.log_in()
        self.stop_server()
        self.logins.with_suffix(".key").unlink()
        self.start_server()
        self.assertEqual(self.status_with(tokens["access_token"]), 401)
        self.assertIn(self.renew(app, tokens).status_code, (400, 401))
        _, again = self.log_in()
        self.assertEqual(self.status_with(again["access_token"]), 400)

    def test_does_not_start_with_a_broken_key(self):
        self.stop_server()
        self.logins.with_suffix(".key").write_text("not a key")
        process = self.launch()
        # A time limit, because a server that starts anyway would wait here for ever.
        self.assertNotEqual(process.wait(timeout=10), 0)
        self.assertIn("does not hold a key", process.stderr.read())

    def test_token_ends_before_the_one_from_overture(self):
        self.fake.login_seconds = 20
        _, tokens = self.log_in()
        self.assertEqual(self.status_with(tokens["access_token"]), 401)

    def test_login_is_never_sent_to_another_computer(self):
        for address in ("https://evil.example/back", "http://localhost@evil.example/"):
            with self.subTest(address):
                self.assertEqual(self.register(redirect_uris=[address]).status_code, 400)

    def test_app_name_cannot_change_the_login_page(self):
        app = self.register(client_name="<script>alert(1)</script>").json()
        self.assertNotIn("<script>", self.open_login_page(app).text)

    def test_refuses_web_pages(self):
        _, tokens = self.log_in()
        self.assertEqual(self.status_with(tokens["access_token"]), 400)
        for header in ({"Origin": "https://evil.example"}, {"Host": "evil.example"}):
            with self.subTest(header):
                status = self.status_with(tokens["access_token"], **header)
                self.assertIn(status, (403, 421))


class LoginStoreTest(unittest.TestCase):
    def new_store(self):
        store = LoginStore.in_memory()
        self.addCleanup(store.close)
        return store

    def test_forgets_what_has_expired(self):
        store = self.new_store()
        now = time.time()
        store.save([
            ("access", "old", now - 1, {"a": 1}),
            ("access", "new", now + 60, {"b": 2}),
        ])
        store.forget_expired()
        self.assertIsNone(store.token("access", "old"))
        self.assertEqual(store.token("access", "new"), {"b": 2})

    def test_an_access_token_is_no_refresh_token(self):
        store = self.new_store()
        store.save([("access", "abc", time.time() + 60, {})])
        self.assertIsNone(store.token("refresh", "abc"))


def tearDownModule():
    server.login.store.close()  # the one made when server.py was imported


if __name__ == "__main__":
    unittest.main()
