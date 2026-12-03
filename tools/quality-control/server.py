"""Bounded reference control point. Expose behind an HTTPS reverse proxy."""
import argparse
import asyncio
import json
import secrets
import time
from contextlib import suppress
from dataclasses import dataclass, field

from aiohttp import WSMsgType, web

MAX_SESSIONS = 64
SESSION_TTL = 180
PERIOD = 1.0
DURATION = {"quick": 16, "deep": 90}


@dataclass
class Session:
    mode: str
    created: float
    deadline: float
    started: float | None = None
    events: list = field(default_factory=list)
    commands: dict = field(default_factory=dict)
    signal: asyncio.Event = field(default_factory=asyncio.Event)
    producer: asyncio.Task | None = None
    ws_open: bool = False
    streams: int = 0
    budget: int = 0

    def elapsed(self):
        return round((time.monotonic() - (self.started or self.created)) * 1000)

    async def produce(self, period):
        self.started = time.monotonic()
        for second in range(DURATION[self.mode]):
            await asyncio.sleep(max(0, self.started + second * period - time.monotonic()))
            if self.mode == "deep" and (65 <= second < 73 or 79 <= second < 87):
                continue
            self.events.append({"seq": len(self.events) + 1, "serverMs": self.elapsed()})
            self.signal.set()
        self.signal.set()


def make_app(period=PERIOD):
    app = web.Application(client_max_size=48 * 1024)
    sessions: dict[str, Session] = {}

    def locate(request):
        session = sessions.get(request.match_info["sid"])
        if session is None or time.monotonic() >= session.deadline:
            raise web.HTTPNotFound()
        return session

    async def capabilities(_):
        return web.json_response({"version": 1, "sse": True, "wss": True, "journal": True, "load": True})

    async def create(request):
        try:
            body = await request.json()
            mode = body["mode"]
            if mode not in DURATION:
                raise ValueError
        except (ValueError, KeyError, TypeError):
            raise web.HTTPBadRequest() from None
        now = time.monotonic()
        for sid, session in list(sessions.items()):
            if session.deadline <= now:
                if session.producer is not None:
                    session.producer.cancel()
                del sessions[sid]
        if len(sessions) >= MAX_SESSIONS:
            raise web.HTTPServiceUnavailable()
        sid = secrets.token_urlsafe(24)
        budget = 256 * 1024 if mode == "quick" else 4 * 1024 * 1024
        sessions[sid] = Session(mode, now, now + SESSION_TTL, budget=budget)
        return web.json_response({"id": sid}, status=201)

    async def events(request):
        session = locate(request)
        try:
            cursor = int(request.headers.get("Last-Event-ID", "0"))
            if not 0 <= cursor <= len(session.events):
                raise ValueError
        except ValueError:
            raise web.HTTPBadRequest() from None
        if session.streams >= 2:
            raise web.HTTPTooManyRequests()
        replay_until = len(session.events)
        response = web.StreamResponse(headers={
            "Content-Type": "text/event-stream",
            "Cache-Control": "no-cache, no-transform",
            "X-Accel-Buffering": "no",
        })
        session.streams += 1
        try:
            await response.prepare(request)
            if session.producer is None:
                session.producer = asyncio.create_task(session.produce(period))
            while True:
                while cursor < len(session.events):
                    event = dict(session.events[cursor], replay=cursor < replay_until)
                    payload = json.dumps(event, separators=(",", ":"))
                    await response.write(f"id: {event['seq']}\ndata: {payload}\n\n".encode())
                    cursor += 1
                if session.producer.done():
                    break
                session.signal.clear()
                await session.signal.wait()
        except ConnectionError:
            pass
        finally:
            session.streams -= 1
        return response

    async def websocket(request):
        session = locate(request)
        if session.ws_open:
            raise web.HTTPConflict()
        ws = web.WebSocketResponse(autoping=False, compress=False, max_msg_size=4608)
        session.ws_open = True
        try:
            await ws.prepare(request)
            async with asyncio.timeout(max(0, session.deadline - time.monotonic())):
                async for message in ws:
                    if message.type != WSMsgType.TEXT:
                        break
                    try:
                        data = json.loads(message.data)
                        nonce = data["nonce"]
                        kind = data["kind"]
                        if not isinstance(nonce, str) or not 1 <= len(nonce) <= 48 or not nonce.isascii():
                            raise ValueError
                        if kind not in ("applied", "command"):
                            raise ValueError
                    except (ValueError, KeyError, TypeError):
                        await ws.close(code=1008)
                        break
                    if kind == "applied":
                        if nonce in session.commands:
                            session.commands[nonce]["applied"] = True
                        continue
                    if len(session.commands) >= 128 and nonce not in session.commands:
                        await ws.close(code=1008)
                        break
                    entry = session.commands.setdefault(nonce, {
                        "nonce": nonce, "receivedMs": session.elapsed(), "stateSent": False, "applied": False,
                    })
                    await ws.send_json({"kind": "ack", "nonce": nonce})
                    await ws.send_json({"kind": "state", "nonce": nonce, "state": entry["receivedMs"]})
                    entry["stateSent"] = True
        except (ConnectionError, TimeoutError):
            pass
        finally:
            session.ws_open = False
        return ws

    async def journal(request):
        session = locate(request)
        return web.json_response({
            "complete": session.producer is not None and session.producer.done() and not session.producer.cancelled(),
            "events": session.events,
            "commands": list(session.commands.values()),
        })

    async def load(request):
        session = locate(request)
        if request.method == "POST":
            length = request.content_length
            if length is None or not 0 < length <= min(session.budget, 32 * 1024):
                raise web.HTTPRequestEntityTooLarge(max_size=32 * 1024, actual_size=length or 0)
            session.budget -= length
            await request.read()
            return web.Response(status=204)
        try:
            total = int(request.query["bytes"])
            if not 0 < total <= min(session.budget, 512 * 1024):
                raise ValueError
        except (ValueError, KeyError):
            raise web.HTTPBadRequest() from None
        session.budget -= total
        response = web.StreamResponse(headers={
            "Content-Type": "application/octet-stream",
            "Content-Length": str(total),
            "Cache-Control": "no-store, no-transform",
        })
        await response.prepare(request)
        while total:
            size = min(total, 4096)
            await response.write(b"q" * size)
            total -= size
            await asyncio.sleep(0.025)
        return response

    async def stop(_):
        tasks = [s.producer for s in sessions.values() if s.producer is not None]
        for task in tasks:
            task.cancel()
        for task in tasks:
            with suppress(asyncio.CancelledError):
                await task

    app.on_cleanup.append(stop)
    app.add_routes([
        web.get("/v1/capabilities", capabilities),
        web.post("/v1/sessions", create),
        web.get("/v1/sessions/{sid}/events", events),
        web.get("/v1/sessions/{sid}/ws", websocket),
        web.get("/v1/sessions/{sid}/journal", journal),
        web.get("/v1/sessions/{sid}/load", load),
        web.post("/v1/sessions/{sid}/load", load),
    ])
    return app


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8080)
    options = parser.parse_args()
    web.run_app(make_app(), host=options.host, port=options.port, access_log=None)
