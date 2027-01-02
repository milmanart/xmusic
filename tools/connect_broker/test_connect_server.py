"""The Connect broker against real WebSocket clients (docs/ARCHITECTURE.md §6, Google sign-in)."""
import asyncio
import base64
import itertools
import json
import time
import urllib.request

import pytest
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import padding, rsa
from websockets.asyncio.client import connect

from connect_server import server as S
from connect_server.google import GoogleKeys

PC = {"name": "Artem-PC", "platform": "windows", "model": "RTX 3060", "app_version": "0.4.0"}
PHONE = {"name": "Pixel", "platform": "android", "model": "Pixel 8", "app_version": "0.1.0"}
TEST_AUD_PC = "test-desktop-client"
TEST_AUD_MOBILE = "test-android-client"
_ids = itertools.count(1)


def _b64u(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def _int_b64u(val: int) -> str:
    n_bytes = (val.bit_length() + 7) // 8
    return _b64u(val.to_bytes(n_bytes, "big"))


_PRIV_KEY = rsa.generate_private_key(public_exponent=65537, key_size=2048)
_PUB_NUMS = _PRIV_KEY.public_key().public_numbers()
_KID = "test-kid-1"
_JWKS = {"keys": [{"kty": "RSA", "kid": _KID, "use": "sig", "alg": "RS256",
                   "n": _int_b64u(_PUB_NUMS.n), "e": _int_b64u(_PUB_NUMS.e)}]}


def make_id_token(
    sub: str = "google-sub-1",
    email: str = "artem@example.com",
    name: str = "Artem Milman",
    picture: str = "https://lh3.googleusercontent.com/a/avatar",
    aud: str = TEST_AUD_PC,
    exp: float | None = None,
    iat: float | None = None,
    nonce: str | None = None,
    email_verified: bool = True,
    iss: str = "https://accounts.google.com",
    kid: str = _KID,
    priv_key=_PRIV_KEY,
) -> str:
    now = int(time.time())
    header = {"alg": "RS256", "kid": kid, "typ": "JWT"}
    claims = {
        "iss": iss,
        "aud": aud,
        "sub": sub,
        "email": email,
        "email_verified": email_verified,
        "name": name,
        "picture": picture,
        "iat": int(iat) if iat is not None else now,
        "exp": int(exp) if exp is not None else now + 3600,
    }
    if nonce is not None:
        claims["nonce"] = nonce
    signing_input = f"{_b64u(json.dumps(header).encode())}.{_b64u(json.dumps(claims).encode())}"
    sig = priv_key.sign(signing_input.encode("ascii"), padding.PKCS1v15(), hashes.SHA256())
    return f"{signing_input}.{_b64u(sig)}"


class Client:
    def __init__(self, ws):
        self.ws = ws
        self.box: list[dict] = []
        self._new = asyncio.Event()
        self._reader = asyncio.create_task(self._read())
        self.device_id = self.token = self.account_id = None

    async def _read(self):
        try:
            async for raw in self.ws:
                self.box.append(json.loads(raw))
                self._new.set()
        except Exception:  # noqa: BLE001
            pass
        self._new.set()

    async def send(self, **msg):
        await self.ws.send(json.dumps(msg))

    async def expect(self, t, timeout=3.0, **match):
        loop = asyncio.get_running_loop()
        end = loop.time() + timeout
        while True:
            for i, m in enumerate(self.box):
                if m.get("t") == t and all(m.get(k) == v for k, v in match.items()):
                    return self.box.pop(i)
            left = end - loop.time()
            if left <= 0:
                raise AssertionError(f"no {t} {match}; got {[m.get('t') for m in self.box]}")
            self._new.clear()
            try:
                await asyncio.wait_for(self._new.wait(), left)
            except asyncio.TimeoutError:
                pass

    async def req(self, t, **body):
        mid = next(_ids)
        await self.send(t=t, id=mid, **body)
        loop = asyncio.get_running_loop()
        end = loop.time() + 5
        while loop.time() < end:
            for i, m in enumerate(self.box):
                if m.get("re") == mid:
                    return self.box.pop(i)
            self._new.clear()
            try:
                await asyncio.wait_for(self._new.wait(), 0.2)
            except asyncio.TimeoutError:
                pass
        raise AssertionError(f"no answer to {t}")

    async def hello(self, device, **caps):
        w = await self.req("hello", proto=2, device=device, caps={"playback": True, **caps})
        assert w["t"] == "welcome", w
        return w

    async def close(self):
        await self.ws.close()
        self._reader.cancel()


class Env:
    def __init__(self, data, audiences=None):
        self.data = data
        self.audiences = set(audiences) if audiences is not None else {TEST_AUD_PC, TEST_AUD_MOBILE}
        self.keys = GoogleKeys(fetch=lambda: (_JWKS, 3600.0))
        self.clients = []

    async def start(self):
        loop = asyncio.get_running_loop()
        ready, self.stop = loop.create_future(), asyncio.Event()
        self.task = asyncio.create_task(
            S.run("127.0.0.1", 0, self.data, False, ready=ready, stop=self.stop,
                  google_audiences=self.audiences, google_keys=self.keys)
        )
        self.broker, server = await ready
        self.port = server.sockets[0].getsockname()[1]
        self.url = f"ws://127.0.0.1:{self.port}/v1/ws"

    async def client(self, token=None):
        headers = {"Authorization": f"Bearer {token}"} if token else None
        c = Client(await connect(self.url, additional_headers=headers, proxy=None))
        self.clients.append(c)
        return c

    async def sign_in_google(
        self,
        sub="google-sub-1",
        email="artem@example.com",
        name="Artem Milman",
        device=PC,
        aud=TEST_AUD_PC,
    ):
        c = await self.client()
        ch_res = await c.req("auth.challenge", op="sign_in")
        assert ch_res["t"] == "auth.challenge", ch_res
        ch = ch_res["challenge"]
        tok = make_id_token(sub=sub, email=email, name=name, aud=aud, nonce=ch)
        r = await c.req("auth.google", id_token=tok, challenge=ch, device=device)
        assert r["t"] == "auth.ok", r
        c.account_id, c.device_id, c.token = r["account_id"], r["device_id"], r["device_token"]
        return c

    async def shutdown(self):
        for c in self.clients:
            await c.close()
        self.stop.set()
        await self.task


def run(tmp_path, body, audiences=None):
    async def main():
        env = Env(tmp_path, audiences=audiences)
        await env.start()
        try:
            await body(env)
        finally:
            await env.shutdown()

    asyncio.run(main())


def test_google_sign_in_profile_and_device_list(tmp_path):
    async def body(env):
        pc = await env.sign_in_google()
        w = await pc.hello(PC, gpu_host=True, host_available=True)
        assert w["profile"]["name"] == "Artem Milman"
        assert w["profile"]["email"] == "artem@example.com"
        assert w["profile"]["picture"] == "https://lh3.googleusercontent.com/a/avatar"
        assert [d["name"] for d in w["devices"]] == ["Artem-PC"] and w["state"]["rev"] == 0

        phone = await env.sign_in_google(device=PHONE, aud=TEST_AUD_MOBILE)
        assert phone.account_id == pc.account_id
        w2 = await phone.hello(PHONE)
        assert {d["name"] for d in w2["devices"]} == {"Artem-PC", "Pixel"}
        devs = (await pc.expect("devices"))["devices"]
        pc_dev = next(d for d in devs if d["name"] == "Artem-PC")
        assert pc_dev["caps"]["gpu_host"] is True and all(d["online"] for d in devs)
        assert all(d["same_lan_hint"] for d in devs)
        assert "device_token" not in str(devs) and "token" not in devs[0]

        # Disconnecting marks offline device without hiding it, and re-signing replaces old offline duplicate
        old_phone_id = phone.device_id
        await phone.close()
        devs2 = (await pc.expect("devices"))["devices"]
        assert [d["name"] for d in devs2 if d["online"]] == ["Artem-PC"]
        assert next(d for d in devs2 if d["device_id"] == old_phone_id)["online"] is False
        phone2 = await env.sign_in_google(device=PHONE, aud=TEST_AUD_MOBILE)
        assert phone2.device_id != old_phone_id
        w3 = await phone2.hello(PHONE)
        assert [d["name"] for d in w3["devices"]].count("Pixel") == 1
        assert old_phone_id not in env.broker.live[pc.account_id].acc["devices"]
    run(tmp_path, body)


def test_google_token_validation_and_auth_required(tmp_path):
    async def body(env):
        c = await env.client()
        assert (await c.req("state.put", base_rev=0, patch={}))["code"] == "auth_required"

        async def _try(tok: str):
            ch = (await c.req("auth.challenge", op="sign_in"))["challenge"]
            return await c.req("auth.google", id_token=tok, challenge=ch, device=PC)

        assert (await c.req("auth.google", id_token="x", challenge="missing", device=PC))["code"] == "bad_challenge"
        assert (await _try("not.a.jwt.at.all"))["code"] == "bad_google_token"
        assert (await _try(make_id_token(aud="other-client")))["code"] == "bad_google_token"  # wrong nonce too
        ch = (await c.req("auth.challenge", op="sign_in"))["challenge"]
        assert (await c.req("auth.google", id_token=make_id_token(aud="other-client", nonce=ch),
                            challenge=ch, device=PC))["code"] == "bad_google_token"
        ch = (await c.req("auth.challenge", op="sign_in"))["challenge"]
        assert (await c.req("auth.google", id_token=make_id_token(exp=time.time() - 3600, nonce=ch),
                            challenge=ch, device=PC))["code"] == "bad_google_token"
        ch = (await c.req("auth.challenge", op="sign_in"))["challenge"]
        assert (await c.req("auth.google", id_token=make_id_token(email_verified=False, nonce=ch),
                            challenge=ch, device=PC))["code"] == "bad_google_token"
        other_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        ch = (await c.req("auth.challenge", op="sign_in"))["challenge"]
        forged = make_id_token(priv_key=other_key, nonce=ch)
        assert (await c.req("auth.google", id_token=forged, challenge=ch, device=PC))["code"] == "bad_google_token"
        ch = (await c.req("auth.challenge", op="sign_in"))["challenge"]
        assert (await c.req("auth.google", id_token=make_id_token(iss="https://evil.example", nonce=ch),
                            challenge=ch, device=PC))["code"] == "bad_google_token"
        ch = (await c.req("auth.challenge", op="sign_in"))["challenge"]
        assert (await c.req("auth.google", id_token=make_id_token(iat=time.time() + 1000, nonce=ch),
                            challenge=ch, device=PC))["code"] == "bad_google_token"
        ch = (await c.req("auth.challenge", op="sign_in"))["challenge"]
        assert (await c.req("auth.google", id_token=make_id_token(kid="unknown-kid", nonce=ch),
                            challenge=ch, device=PC))["code"] == "bad_google_token"
        none_h = _b64u(json.dumps({"alg": "none", "typ": "JWT"}).encode())
        env.broker.rl = type(env.broker.rl)()
        none_c = _b64u(json.dumps({"iss": "https://accounts.google.com", "aud": TEST_AUD_PC,
                                   "sub": "x", "exp": int(time.time()) + 3600}).encode())
        ch = (await c.req("auth.challenge", op="sign_in"))["challenge"]
        assert (await c.req("auth.google", id_token=f"{none_h}.{none_c}.", challenge=ch, device=PC))["code"] == "bad_google_token"
    run(tmp_path, body)


def test_google_sign_in_is_rate_limited(tmp_path):
    async def body(env):
        c = await env.client()
        codes = [(await c.req("auth.google", id_token="bad", challenge="bad", device=PC))["code"] for _ in range(21)]
        assert codes[:20] == ["bad_challenge"] * 20 and codes[20] == "rate_limited"
    run(tmp_path, body)


def test_token_sign_in_and_bad_token(tmp_path):
    async def body(env):
        pc = await env.sign_in_google()
        await pc.close()
        again = await env.client(token=pc.token)
        ok = await again.expect("auth.ok")
        assert ok["device_id"] == pc.device_id and "device_token" not in ok
        await again.hello(PC)
        bad = await env.client(token="forged")
        assert (await bad.expect("error"))["code"] == "bad_token"
    run(tmp_path, body)


def test_state_only_from_the_active_device(tmp_path):
    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC)
        phone = await env.sign_in_google(device=PHONE, aud=TEST_AUD_MOBILE)
        await phone.hello(PHONE)
        queue = {"context": "playlist:PL1", "items": [{"video_id": "v1", "title": "One"}, {"video_id": "v2", "title": "Two"}]}
        r = await pc.req("state.put", base_rev=0, patch={"track_id": "v1", "index": 0, "position_ms": 0, "is_playing": True}, queue=queue)
        assert r["t"] == "ok" and r["rev"] == 1
        st = (await phone.expect("state"))["state"]
        q = (await phone.expect("queue"))["queue"]
        assert st["active_device_id"] == pc.device_id and st["is_playing"] and st["queue_ver"] == 1 == q["ver"]
        assert (await phone.req("state.put", base_rev=1, patch={"is_playing": False}))["code"] == "not_active"
        stale = await pc.req("state.put", base_rev=0, patch={"volume": 0.5})
        assert stale["code"] == "stale_rev" and stale["state"]["rev"] == 1
        assert (await pc.req("state.put", base_rev=1, patch={"bogus": 1}))["code"] == "bad_message"
    run(tmp_path, body)


def test_remote_command_and_timeout(tmp_path, monkeypatch):
    monkeypatch.setattr(S, "CMD_TIMEOUT_S", 0.3)

    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC)
        phone = await env.sign_in_google(device=PHONE, aud=TEST_AUD_MOBILE)
        await phone.hello(PHONE)
        assert (await phone.req("cmd", action="pause"))["code"] == "no_active_device"
        await pc.req("state.put", base_rev=0, patch={"track_id": "v1", "is_playing": True})
        await phone.send(t="cmd", id=77, action="seek", args={"position_ms": 61000})
        cmd = await pc.expect("cmd")
        assert cmd["from"] == phone.device_id and cmd["action"] == "seek" and cmd["args"] == {"position_ms": 61000}
        await pc.send(t="cmd.result", re=77, to=phone.device_id, ok=True)
        assert (await phone.expect("cmd.result", re=77))["ok"] is True
        await phone.send(t="cmd", id=78, action="pause")
        await pc.expect("cmd")
        assert (await phone.expect("error", re=78))["code"] == "timeout"
    run(tmp_path, body)


def test_transfer_with_yield_without_yield_and_serialized(tmp_path, monkeypatch):
    monkeypatch.setattr(S, "YIELD_TIMEOUT_S", 0.4)

    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC)
        phone = await env.sign_in_google(device=PHONE, aud=TEST_AUD_MOBILE)
        await phone.hello(PHONE)
        await pc.req("state.put", base_rev=0, patch={"track_id": "v1", "position_ms": 3000, "is_playing": True})

        await phone.send(t="transfer", id=5, to=phone.device_id, play=True)
        y = await pc.expect("yield")
        st = (await pc.expect("state"))["state"]
        await pc.send(t="state.put", base_rev=st["rev"], patch={"position_ms": 5000, "is_playing": False})
        await pc.send(t="yielded", xfer=y["xfer"])
        take = await phone.expect("take")
        assert take["play"] is True and take["state"]["active_device_id"] == phone.device_id
        assert take["state"]["position_ms"] == 5000 and take["state"]["is_playing"] is False
        await phone.send(t="take.ack", xfer=take["xfer"], ok=True)
        assert (await phone.expect("transfer.done", re=5))["to"] == phone.device_id

        r = await phone.req("state.put", base_rev=take["state"]["rev"], patch={"is_playing": True})
        assert r["t"] == "ok"
        await asyncio.sleep(0.2)
        await pc.send(t="transfer", id=6, to=pc.device_id, play=True)
        await phone.expect("yield")
        take2 = await pc.expect("take", timeout=3)
        assert take2["state"]["active_device_id"] == pc.device_id
        assert take2["state"]["position_ms"] >= 5000 + 200 + 300
        await pc.send(t="take.ack", xfer=take2["xfer"], ok=True)
        await pc.expect("transfer.done", re=6)

        # Active initiator transferring away yields on its own socket without timing out
        r_upd = await pc.req("state.put", base_rev=take2["state"]["rev"], patch={"is_playing": True})
        assert r_upd["t"] == "ok"
        t0 = asyncio.get_running_loop().time()
        await pc.send(t="transfer", id=7, to=phone.device_id, play=True)
        y2 = await pc.expect("yield")
        await pc.send(t="yielded", xfer=y2["xfer"], position_ms=7777)
        take3 = await phone.expect("take", timeout=0.35)
        assert asyncio.get_running_loop().time() - t0 < 0.35
        assert take3["state"]["active_device_id"] == phone.device_id and take3["state"]["position_ms"] == 7777
        await phone.send(t="take.ack", xfer=take3["xfer"], ok=True)
        await pc.expect("transfer.done", re=7)

        # Concurrent transfers on the same account are serialized cleanly
        async def auto_ack_take(cl):
            tk = await cl.expect("take")
            await cl.send(t="take.ack", xfer=tk["xfer"], ok=True)
            return tk

        t1 = asyncio.create_task(phone.req("transfer", to=phone.device_id, play=False))
        t2 = asyncio.create_task(pc.req("transfer", to=pc.device_id, play=False))
        ack1 = asyncio.create_task(auto_ack_take(phone))
        ack2 = asyncio.create_task(auto_ack_take(pc))
        r1, r2, _, _ = await asyncio.gather(t1, t2, ack1, ack2)
        assert r1["t"] == "transfer.done" and r2["t"] == "transfer.done"
    run(tmp_path, body)


def test_claim_from_paused_and_yielded_carries_track(tmp_path):
    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC, gpu_host=True)
        phone = await env.sign_in_google(device=PHONE, aud=TEST_AUD_MOBILE)
        await phone.hello(PHONE)

        # PC starts on v1, then pauses while staying online
        r0 = await pc.req("state.put", base_rev=0, patch={"track_id": "v1", "index": 0, "is_playing": False},
                          queue={"items": [{"video_id": "v1", "title": "Old"}]})
        assert r0["t"] == "ok"
        await pc.expect("state")
        await phone.expect("state")

        # Phone starts playing v2 locally -> must claim active_device_id even though paused PC is still online
        r1 = await phone.req("state.put", base_rev=r0["rev"],
                             patch={"track_id": "v2", "index": 0, "is_playing": True},
                             queue={"items": [{"video_id": "v2", "title": "Phone Song"}]})
        assert r1["t"] == "ok"
        st = (await pc.expect("state"))["state"]
        assert st["active_device_id"] == phone.device_id and st["track_id"] == "v2"
        await phone.expect("state")
        for client in (pc, phone):
            while (await client.expect("queue"))["queue"]["items"][0]["video_id"] != "v2":
                pass

        # Transfer back to PC while phone yields updated track v3 + index + queue
        await pc.send(t="transfer", id=20, to=pc.device_id, play=True)
        y = await phone.expect("yield")
        await phone.send(t="yielded", xfer=y["xfer"], track_id="v3", index=0, position_ms=1234,
                         queue={"items": [{"video_id": "v3", "title": "Latest Phone Song"}]})
        take = await pc.expect("take", timeout=1.0)
        await pc.send(t="take.ack", xfer=take["xfer"], ok=True)
        assert take["state"]["track_id"] == "v3"
        assert take["state"]["position_ms"] == 1234
        assert take["queue"]["items"][0]["video_id"] == "v3"
        for client in (pc, phone):
            shared_queue = (await client.expect("queue"))["queue"]
            shared_state = (await client.expect("state"))["state"]
            assert shared_queue["items"][0]["video_id"] == "v3"
            assert shared_queue["ver"] == shared_state["queue_ver"]
            assert shared_state["track_id"] == "v3"

        playback_meta = {"stream": {"codec": "Opus", "kbps": 256, "premium": True},
                         "focus": {"label": "CPU", "ready": True}, "duration_ms": 190_000}
        response = await pc.req("state.put", base_rev=take["state"]["rev"], patch={"playback_meta": playback_meta})
        assert response["t"] == "ok"
        assert (await phone.expect("state"))["state"]["playback_meta"] == playback_meta
        await phone.send(t="yielded", xfer=y["xfer"], track_id="v2", index=0, position_ms=0)
        await phone.req("time", c0=0)
        result = await pc.req("state.put", base_rev=response["rev"], patch={"track_id": "v4"})
        assert result["t"] == "ok"
        assert "playback_meta" not in (await phone.expect("state"))["state"]
    run(tmp_path, body)


def test_signalling_stays_inside_the_account(tmp_path):
    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC, gpu_host=True)
        phone = await env.sign_in_google(device=PHONE, aud=TEST_AUD_MOBILE)
        await phone.hello(PHONE)
        await phone.send(t="rtc.offer", to=pc.device_id, sid="s1", sdp="v=0 offer")
        offer = await pc.expect("rtc.offer")
        assert offer == {"t": "rtc.offer", "from": phone.device_id, "sid": "s1", "sdp": "v=0 offer"}
        await pc.send(t="rtc.ice", to=phone.device_id, sid="s1", candidate="candidate:1 1 udp 1 192.168.1.2 5000 typ host",
                      sdp_mid="0", sdp_mline_index=0)
        assert (await phone.expect("rtc.ice"))["candidate"].endswith("typ host")

        stranger = await env.sign_in_google(sub="google-sub-2", email="other@example.com", device=PHONE)
        await stranger.hello(PHONE)
        r = await stranger.req("rtc.offer", to=pc.device_id, sid="s2", sdp="evil")
        assert r["code"] == "device_offline"
        await asyncio.sleep(0.2)
        assert not any(m.get("t") == "rtc.offer" for m in pc.box)
    run(tmp_path, body)


def test_same_lan_compares_public_ipv4_or_ipv6_prefix():
    assert S.same_lan("203.0.113.5", "203.0.113.5")
    assert not S.same_lan("203.0.113.5", "203.0.113.6")
    assert S.same_lan("2001:db8:1:2::10", "2001:db8:1:2:aaaa::1")
    assert not S.same_lan("2001:db8:1:2::10", "2001:db8:1:3::10")
    assert S.same_lan("::ffff:203.0.113.5", "203.0.113.5")
    assert not S.same_lan("203.0.113.5", "2001:db8:1:2::10")
    assert not S.same_lan("?", "?") and not S.same_lan(None, "203.0.113.5")


async def _host_seen(c, did, timeout=3.0):
    """Skip older device pushes until one names `did` (None: no host) as the account's Focus host."""
    loop = asyncio.get_running_loop()
    end = loop.time() + timeout
    while True:
        m = await c.expect("devices", timeout=max(0.05, end - loop.time()))
        if (m["host"] or {}).get("device_id") == did:
            return m


def test_one_focus_host_per_account(tmp_path):
    async def body(env):
        pc = await env.sign_in_google()
        w = await pc.hello(PC, gpu_host=True, host_available=True)
        assert w["host"]["device_id"] == pc.device_id and w["host"]["online"] is True
        phone = await env.sign_in_google(device=PHONE, aud=TEST_AUD_MOBILE)
        # a switched-on setting alone does not steal the role (a stale one would, on every reconnect)
        await phone.hello(PHONE, gpu_host=True)
        rel = await phone.expect("host.release")
        assert rel["host"]["device_id"] == pc.device_id
        devs = await pc.expect("devices")
        assert devs["host"]["device_id"] == pc.device_id
        assert not next(d for d in devs["devices"] if d["device_id"] == phone.device_id)["caps"]["gpu_host"]

        # the user switches it on here: the role moves and the old host is told to stop
        r = await phone.req("device.update", caps={"gpu_host": True, "host_available": True}, host_takeover=True)
        assert r["t"] == "ok"
        rel = await pc.expect("host.release")
        assert rel["host"]["device_id"] == phone.device_id
        devs = await _host_seen(pc, phone.device_id)
        by_id = {d["device_id"]: d for d in devs["devices"]}
        assert by_id[pc.device_id]["caps"]["gpu_host"] is False and by_id[phone.device_id]["caps"]["gpu_host"] is True

        # the old host comes back with its setting still on: it is switched off, the phone keeps the role
        await pc.close()
        pc2 = await env.client(pc.token)
        w = await pc2.hello(PC, gpu_host=True)
        assert w["host"]["device_id"] == phone.device_id
        await pc2.expect("host.release")
        r = await pc2.req("device.update", caps={"gpu_host": True}, host_takeover="yes")
        assert r["t"] == "error"

        # switching it off frees the role; a removed host frees it too
        await phone.req("device.update", caps={"gpu_host": False})
        await _host_seen(pc2, None)
        await pc2.req("device.update", caps={"gpu_host": True})
        await _host_seen(phone, pc.device_id)
        await phone.req("device.revoke", device_id=pc.device_id)
        await _host_seen(phone, None)
    run(tmp_path, body)


def test_focus_offers_go_only_to_the_host_inside_one_network(tmp_path):
    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC, gpu_host=True)
        phone = await env.sign_in_google(device=PHONE, aud=TEST_AUD_MOBILE)
        await phone.hello(PHONE)
        tablet = await env.sign_in_google(device={**PHONE, "name": "Tab"}, aud=TEST_AUD_MOBILE)
        await tablet.hello({**PHONE, "name": "Tab"})
        r = await phone.req("rtc.offer", to=tablet.device_id, sid="s1", sdp="v=0")
        assert r["code"] == "not_host" and r["sid"] == "s1"

        env.broker.live[phone.account_id].conns[phone.device_id].ip = "198.51.100.7"  # the phone left the Wi-Fi
        r = await phone.req("rtc.offer", to=pc.device_id, sid="s2", sdp="v=0")
        assert r["code"] == "not_same_lan" and r["sid"] == "s2"
        await asyncio.sleep(0.2)
        assert not any(m.get("t") == "rtc.offer" for m in pc.box + tablet.box)
    run(tmp_path, body)


def test_pair_code_is_single_use(tmp_path):
    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC)
        code = (await pc.req("pair.create"))["code"]
        assert len(code) == 6 and code.isdigit()  # the phone takes six; guessing is stopped per code (item 23)
        tablet = await env.client()
        pair_task = asyncio.create_task(tablet.req("auth.pair", code=code, device={**PHONE, "name": "Tab"}))
        confirm = await pc.expect("pair.confirm")
        await pc.req("pair.approve", req_id=confirm["req_id"], approve=True)
        ok = await pair_task
        assert ok["t"] == "auth.ok" and ok["device_token"]
        again = await env.client()
        assert (await again.req("auth.pair", code=code, device=PHONE))["code"] == "bad_code"
    run(tmp_path, body)


def test_revoke_removes_device(tmp_path):
    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC)
        phone = await env.sign_in_google(device=PHONE, aud=TEST_AUD_MOBILE)
        await phone.hello(PHONE)
        assert (await pc.req("device.revoke", device_id=phone.device_id))["t"] == "ok"
        await asyncio.sleep(0.2)
        assert phone.ws.close_code == 4001
        gone = await env.client(token=phone.token)
        assert (await gone.expect("error"))["code"] == "bad_token"
    run(tmp_path, body)


def test_state_and_history_survive_a_restart(tmp_path):
    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC)
        q = {"items": [{"video_id": "v1", "title": "One"}, {"video_id": "v2", "title": "Two"}]}
        await pc.req("state.put", base_rev=0, patch={"track_id": "v1", "is_playing": True}, queue=q)
        await pc.req("state.put", base_rev=1, patch={"track_id": "v2", "position_ms": 42000, "is_playing": False})
        hist = await pc.req("history.get", limit=10)
        assert [h["track_id"] for h in hist["items"]] == ["v1"] and hist["items"][0]["title"] == "One"
        assert hist["items"][0]["device_id"] == pc.device_id
        token = pc.token
        await env.shutdown()
        env.clients = []
        await env.start()
        back = await env.client(token=token)
        await back.expect("auth.ok")
        w = await back.hello(PC)
        assert w["state"]["track_id"] == "v2" and w["state"]["position_ms"] == 42000
        assert [i["video_id"] for i in w["queue"]["items"]] == ["v1", "v2"]
    run(tmp_path, body)


def test_account_delete_requires_fresh_google_reauth(tmp_path):
    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC)
        ch1 = (await pc.req("auth.challenge", op="delete"))["challenge"]
        stale = make_id_token(iat=time.time() - 1200, nonce=ch1)
        assert (await pc.req("account.delete", id_token=stale, challenge=ch1, confirm=True))["code"] == "reauth_required"
        ch2 = (await pc.req("auth.challenge", op="delete"))["challenge"]
        wrong_user = make_id_token(sub="google-sub-other", nonce=ch2)
        assert (await pc.req("account.delete", id_token=wrong_user, challenge=ch2, confirm=True))["code"] == "reauth_required"
        ch3 = (await pc.req("auth.challenge", op="delete"))["challenge"]
        assert (await pc.req("account.delete", id_token="bad", challenge=ch3, confirm=True))["code"] == "bad_google_token"
        ch4 = (await pc.req("auth.challenge", op="delete"))["challenge"]
        assert (await pc.req("account.delete", id_token=make_id_token(nonce=ch4), challenge=ch4, confirm=True))["t"] == "ok"
        await asyncio.sleep(0.2)
        assert pc.ws.close_code == 4002
        assert not list((env.data / "accounts").glob("*.json"))
        again = await env.sign_in_google()  # recreating account with same sub succeeds
        assert again.account_id != pc.account_id
    run(tmp_path, body)


def test_analytics_upload_is_stored_per_device_and_can_be_erased(tmp_path):
    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC)
        event = {"eventId": "ev_1", "type": "model_metrics", "createdUtcMs": 1700000000000,
                 "schemaVersion": 1, "payloadJson": "{\"preferredModel\":\"linear\"}"}
        r = await pc.req("analytics", events=[event])
        assert r["t"] == "analytics.ack" and r["count"] == 1, r
        path = env.broker.store.root / "analytics" / f"{pc.account_id}_{pc.device_id}.jsonl"
        lines = path.read_text("utf-8").splitlines()
        assert len(lines) == 1 and json.loads(lines[0]) == event
        # Invalid batches are rejected and never create a file for another device.
        assert (await pc.req("analytics", events=[{"eventId": "missing-type"}]))["code"] == "bad_message"
        assert (await pc.req("analytics", events=[]))["code"] == "bad_message"
        assert (await pc.req("analytics.clear"))["t"] == "analytics.cleared"
        assert not path.exists()
    run(tmp_path, body)


def test_set_volume_expected_device_guard(tmp_path):
    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC)
        phone = await env.sign_in_google(device=PHONE, aud=TEST_AUD_MOBILE)
        await phone.hello(PHONE)
        assert (await pc.req("state.put", base_rev=0, patch={"is_playing": True}))["t"] == "ok"

        stale = await phone.req("cmd", action="set_volume",
                                args={"volume": 0.5, "expected_device_id": "not-the-active-device"})
        assert stale["t"] == "error" and stale["code"] == "wrong_active_device", stale
        assert not any(m.get("t") == "cmd" for m in pc.box)

        mid = next(_ids)
        await phone.send(t="cmd", id=mid, action="set_volume",
                         args={"volume": 0.5, "expected_device_id": pc.device_id})
        cmd = await pc.expect("cmd", action="set_volume")
        assert cmd["args"] == {"volume": 0.5, "expected_device_id": pc.device_id}
        await pc.send(t="cmd.result", re=mid, to=phone.device_id, ok=True)
    run(tmp_path, body)


def test_healthz_and_unknown_paths(tmp_path):
    async def body(env):
        loop = asyncio.get_running_loop()
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        ok = await loop.run_in_executor(None, lambda: opener.open(f"http://127.0.0.1:{env.port}/healthz").read())
        assert ok == b"ok\n"
        with pytest.raises(Exception):
            await loop.run_in_executor(None, lambda: opener.open(f"http://127.0.0.1:{env.port}/admin").read())
    run(tmp_path, body)


def test_hello_rejects_other_protocol_versions(tmp_path):
    async def body(env):
        pc = await env.sign_in_google()
        r = await pc.req("hello", proto=99, device=PC, caps={})
        assert r["code"] == "proto_unsupported" and r["proto"] == 2
    run(tmp_path, body)


def test_yt_sync_relays_within_account_only(tmp_path):
    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC)
        phone = await env.sign_in_google(device=PHONE, aud=TEST_AUD_MOBILE)
        await phone.hello(PHONE)
        other = await env.sign_in_google(sub="google-sub-other", email="other@example.com")
        await other.hello(PC)

        mid = 777
        await phone.send(t="yt.sync.req", id=mid, to=pc.device_id, sid="s1", challenge="ch1")
        req = await pc.expect("yt.sync.req")
        assert req["from"] == phone.device_id and req["sid"] == "s1" and req["id"] == mid and req["challenge"] == "ch1"

        await pc.send(t="yt.sync.res", to=req["from"], re=req["id"], sid="s1", nonce="abc", ct="cipher")
        res = await phone.expect("yt.sync.res")
        assert res["re"] == mid and res["nonce"] == "abc" and res["ct"] == "cipher"

        await phone.send(t="yt.sync.ack", to=pc.device_id, sid="s1", ok=True)
        ack = await pc.expect("yt.sync.ack")
        assert ack["from"] == phone.device_id and ack["sid"] == "s1" and ack["ok"] is True

        cross = await other.req("yt.sync.req", to=pc.device_id, sid="s2", challenge="ch2")
        assert cross["code"] == "device_offline"
    run(tmp_path, body)


def test_prefs_sync_lww_tombstone_and_validation(tmp_path):
    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC)
        phone = await env.sign_in_google(device=PHONE, aud=TEST_AUD_MOBILE)
        await phone.hello(PHONE)

        empty = await pc.req("prefs.get")
        assert empty["t"] == "prefs.state" and empty["erase_epoch"] == 0 and empty["devices"] == {}

        bucket1 = {
            "schema_version": 1,
            "seq": 2,
            "erase_epoch": 0,
            "device_kind": "desktop",
            "ref_utc_ms": 1_766_700_000_000,
            "global": {"focus": 3.0},
            "hours": {"wd:14": {"focus": 2.0}},
            "months": {"12": {"focus": 3.0}},
            "impressions": {"focus": 4.0, "relax": 6.0},
        }
        ack = await pc.req("prefs.put", bucket=bucket1)
        assert ack["t"] == "prefs.ack" and ack["seq"] == 2 and ack["erase_epoch"] == 0
        pushed = await phone.expect("prefs.state")
        assert pushed["devices"][pc.device_id]["global"]["focus"] == 3.0

        # Older seq is ignored (monotonic LWW).
        stale_seq = dict(bucket1, seq=1, global_unused=None)
        stale_seq["global"] = {"relax": 99.0}
        del stale_seq["global_unused"]
        ack_stale = await pc.req("prefs.put", bucket=stale_seq)
        assert ack_stale["t"] == "prefs.ack" and ack_stale["seq"] == 2
        got = await phone.req("prefs.get")
        assert got["devices"][pc.device_id]["global"] == {"focus": 3.0}

        # Invalid payloads rejected.
        bad_key = dict(bucket1, seq=3)
        bad_key["global"] = {"BAD-KEY!": 1.0}
        assert (await pc.req("prefs.put", bucket=bad_key))["code"] == "bad_message"
        bad_neg = dict(bucket1, seq=3)
        bad_neg["global"] = {"focus": -1.0}
        assert (await pc.req("prefs.put", bucket=bad_neg))["code"] == "bad_message"
        bad_kind = dict(bucket1, seq=3, device_kind="toaster")
        assert (await pc.req("prefs.put", bucket=bad_kind))["code"] == "bad_message"

        # prefs.clear bumps erase_epoch and tombstone beats stale epoch writes.
        cleared = await pc.req("prefs.clear")
        assert cleared["t"] == "prefs.cleared" and cleared["erase_epoch"] == 1
        clear_push = await phone.expect("prefs.state")
        assert clear_push["erase_epoch"] == 1 and clear_push["devices"] == {}

        stale_epoch_bucket = dict(bucket1, seq=10, erase_epoch=0)
        res = await phone.req("prefs.put", bucket=stale_epoch_bucket)
        assert res["t"] == "prefs.state" and res["erase_epoch"] == 1 and res["devices"] == {}

        # Future erase_epoch bucket is rejected instead of stored under older doc epoch.
        future_epoch_bucket = dict(bucket1, seq=1, erase_epoch=99)
        res_future = await phone.req("prefs.put", bucket=future_epoch_bucket)
        assert res_future["t"] == "prefs.state" and res_future["erase_epoch"] == 1 and res_future["devices"] == {}
        assert res_future["state_rev"] >= 1

        # Revoking a device removes its bucket and broadcasts updated state_rev; deleting account removes file.
        phone_bucket = dict(bucket1, seq=1, erase_epoch=1, device_kind="mobile")
        ack_phone = await phone.req("prefs.put", bucket=phone_bucket)
        assert ack_phone["t"] == "prefs.ack"
        rev = await pc.req("device.revoke", device_id=phone.device_id)
        assert rev["t"] == "ok"
        await asyncio.sleep(0.05)
        after_rev = await pc.req("prefs.get")
        assert phone.device_id not in after_rev["devices"]
        assert after_rev["state_rev"] > ack_phone["state_rev"]
        assert (env.broker.store.root / "prefs" / f"{pc.account_id}.json").is_file()
    run(tmp_path, body)
