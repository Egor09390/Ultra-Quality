import asyncio
import json
import unittest

from aiohttp.test_utils import TestClient, TestServer

from server import make_app


class ContractTest(unittest.IsolatedAsyncioTestCase):
    async def test_replay_state_ack_and_journal(self):
        async with TestClient(TestServer(make_app(period=0.015))) as client:
            caps = await (await client.get("/v1/capabilities")).json()
            self.assertEqual(caps["version"], 1)
            self.assertTrue(all(caps[key] for key in ("sse", "wss", "journal")))
            session = await (await client.post("/v1/sessions", json={"mode": "quick"})).json()
            root = f"/v1/sessions/{session['id']}"
            async with client.get(root + "/events") as response:
                first = await asyncio.wait_for(response.content.readline(), 2)
                self.assertEqual(first, b"id: 1\n")
            async with client.ws_connect(root + "/ws") as ws:
                await ws.send_json({"kind": "command", "nonce": "check"})
                self.assertEqual(await ws.receive_json(timeout=2), {"kind": "ack", "nonce": "check"})
                state = await ws.receive_json(timeout=2)
                self.assertEqual((state["kind"], state["nonce"]), ("state", "check"))
                await ws.send_json({"kind": "applied", "nonce": state["nonce"]})
            await asyncio.sleep(0.07)
            async with client.get(root + "/events", headers={"Last-Event-ID": "1"}) as response:
                lines = (await asyncio.wait_for(response.text(), 2)).splitlines()
                updates = [json.loads(line[6:]) for line in lines if line.startswith("data: ")]
            self.assertEqual([item["seq"] for item in updates], list(range(2, 17)))
            self.assertTrue(updates[0]["replay"])
            self.assertFalse(updates[-1]["replay"])
            journal = await (await client.get(root + "/journal")).json()
            self.assertTrue(journal["complete"])
            self.assertEqual(len(journal["events"]), 16)
            self.assertTrue(journal["commands"][0]["applied"])

    async def test_invalid_capability_route_and_budget(self):
        async with TestClient(TestServer(make_app())) as client:
            self.assertEqual((await client.get("/other/v1/capabilities")).status, 404)
            self.assertEqual((await client.post("/v1/sessions", json={"mode": "bad"})).status, 400)
            session = await (await client.post("/v1/sessions", json={"mode": "quick"})).json()
            root = f"/v1/sessions/{session['id']}"
            self.assertEqual((await client.get(root + "/load?bytes=262145")).status, 400)
            response = await client.get(root + "/load?bytes=8192")
            self.assertEqual(len(await response.read()), 8192)
            self.assertEqual((await client.post(root + "/load", data=b"z" * 32769)).status, 413)


if __name__ == "__main__":
    unittest.main()
