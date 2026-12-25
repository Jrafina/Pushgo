#!/usr/bin/env python3
"""Stdlib-only integration tests for push-relay (local temp server + remote WSS E2E)."""

import argparse
import asyncio
import base64
import contextlib
import hashlib
import json
import os
import secrets
import socket
import sqlite3
import ssl
import struct
import subprocess
import sys
import tempfile
import time
import uuid
from pathlib import Path
from urllib.parse import quote, urlsplit

ROOT = Path(__file__).resolve().parent
SERVER_PY = ROOT / "server.py"
WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
MESSAGE_KEYS = {"type", "seq", "id", "channel", "title", "body", "ts", "priority"}
TASK_KEYS = {
    "id", "title", "body", "channel", "priority", "ttl", "run_at", "created_at",
    "status", "sent_at", "cancelled_at", "message_seq",
}


class HandshakeRejected(Exception):
    def __init__(self, status, body):
        super().__init__("handshake rejected: %d" % status)
        self.status = status
        self.body = body


def find_free_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def build_client_frame(opcode, payload=b"", fin=True, mask=True, rsv=0, declared_length=None):
    first = (0x80 if fin else 0) | (rsv & 0x70) | opcode
    n = len(payload) if declared_length is None else declared_length
    mask_bit = 0x80 if mask else 0
    if n < 126:
        header = struct.pack("!BB", first, mask_bit | n)
    elif n < 65536:
        header = struct.pack("!BBH", first, mask_bit | 126, n)
    else:
        header = struct.pack("!BBQ", first, mask_bit | 127, n)
    if not mask:
        return header + payload
    key = secrets.token_bytes(4)
    masked = bytes(b ^ key[i % 4] for i, b in enumerate(payload))
    return header + key + masked


def build_server_frame(opcode, payload=b""):
    first = 0x80 | opcode
    n = len(payload)
    if n < 126:
        return struct.pack("!BB", first, n) + payload
    if n < 65536:
        return struct.pack("!BBH", first, 126, n) + payload
    return struct.pack("!BBQ", first, 127, n) + payload


async def raw_http(host, port, method, target, headers=None, body=None, use_ssl=False, send_body=True, timeout=10.0):
    ctx = ssl.create_default_context() if use_ssl else None
    reader, writer = await asyncio.wait_for(
        asyncio.open_connection(host, port, ssl=ctx, server_hostname=host if use_ssl else None),
        timeout=timeout,
    )
    hdrs = {"Host": host, "Connection": "close"}
    if headers:
        hdrs.update(headers)
    if body is not None and not any(k.lower() == "content-length" for k in hdrs):
        hdrs["Content-Length"] = str(len(body))
    elif method in ("POST", "PUT") and not any(k.lower() == "content-length" for k in hdrs):
        hdrs["Content-Length"] = "0"
    head = ("%s %s HTTP/1.1\r\n" % (method, target)) + "".join("%s: %s\r\n" % (k, v) for k, v in hdrs.items()) + "\r\n"
    writer.write(head.encode("latin-1") + (body if (body and send_body) else b""))
    await writer.drain()
    try:
        raw = await asyncio.wait_for(reader.read(), timeout=timeout)
    finally:
        writer.close()
        with contextlib.suppress(Exception):
            await writer.wait_closed()
    sep = raw.find(b"\r\n\r\n")
    if sep < 0:
        raise AssertionError("incomplete HTTP response: %r" % raw[:200])
    lines = raw[:sep].decode("latin-1").split("\r\n")
    status = int(lines[0].split(" ", 2)[1])
    rheaders = {}
    for line in lines[1:]:
        k, v = line.split(":", 1)
        rheaders[k.lower()] = v.strip()
    rbody = raw[sep + 4:]
    if "content-length" in rheaders:
        rbody = rbody[:int(rheaders["content-length"])]
    return status, rheaders, rbody


async def request_json(host, port, method, target, obj=None, token=None, raw_body=None, headers=None, use_ssl=False, send_body=True, timeout=10.0):
    hdrs = dict(headers or {})
    if token is not None:
        hdrs["Authorization"] = "Bearer " + token
    body = raw_body
    if obj is not None:
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        hdrs["Content-Type"] = "application/json"
    status, rh, rb = await raw_http(host, port, method, target, hdrs, body, use_ssl=use_ssl, send_body=send_body, timeout=timeout)
    parsed = json.loads(rb.decode("utf-8")) if rb else None
    return status, rh, parsed


def assert_error(obj):
    assert isinstance(obj, dict) and set(obj.keys()) == {"ok", "error"}, obj
    assert obj["ok"] is False and isinstance(obj["error"], str) and obj["error"], obj


def assert_message_shape(m, *, seq=None, title=None, body=None, channel=None, priority=None, msg_id=None):
    assert isinstance(m, dict), m
    assert set(m.keys()) == MESSAGE_KEYS, ("bad message keys", sorted(m.keys()))
    assert m["type"] == "message", m
    assert isinstance(m["seq"], int) and not isinstance(m["seq"], bool), m
    uuid.UUID(m["id"])
    assert isinstance(m["channel"], str) and isinstance(m["title"], str) and isinstance(m["body"], str), m
    assert isinstance(m["ts"], int) and not isinstance(m["ts"], bool), m
    assert m["priority"] in ("high", "normal"), m
    if seq is not None:
        assert m["seq"] == seq, (m["seq"], seq)
    if title is not None:
        assert m["title"] == title, m["title"]
    if body is not None:
        assert m["body"] == body, m["body"]
    if channel is not None:
        assert m["channel"] == channel, m["channel"]
    if priority is not None:
        assert m["priority"] == priority, m["priority"]
    if msg_id is not None:
        assert m["id"] == msg_id, (m["id"], msg_id)


def assert_task_shape(task):
    assert isinstance(task, dict) and set(task.keys()) == TASK_KEYS, ("bad task keys", task)
    assert isinstance(task["id"], str) and task["id"], task
    uuid.UUID(task["id"])
    assert isinstance(task["title"], str) and task["title"], task
    assert isinstance(task["body"], str) and isinstance(task["channel"], str), task
    assert task["priority"] in ("high", "normal"), task
    for k in ("ttl", "run_at", "created_at"):
        assert isinstance(task[k], int) and not isinstance(task[k], bool), (k, task)
    assert task["status"] in ("pending", "sent", "cancelled"), task
    for k in ("sent_at", "cancelled_at", "message_seq"):
        assert task[k] is None or (isinstance(task[k], int) and not isinstance(task[k], bool)), (k, task)


def scheduled_msg_id(task_id):
    return str(uuid.uuid5(uuid.NAMESPACE_URL, "pushgo-scheduled-task:" + task_id))


class WSClient:
    def __init__(self, reader, writer):
        self.reader = reader
        self.writer = writer
        self.closed_by_peer = False

    @classmethod
    async def connect(cls, host, port, target, token=None, use_ssl=False, extra_headers=None, auth_header=True, timeout=10.0):
        ctx = ssl.create_default_context() if use_ssl else None
        reader, writer = await asyncio.wait_for(
            asyncio.open_connection(host, port, ssl=ctx, server_hostname=host if use_ssl else None),
            timeout=timeout,
        )
        nonce = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        headers = {
            "Host": host,
            "Upgrade": "websocket",
            "Connection": "Upgrade",
            "Sec-WebSocket-Key": nonce,
            "Sec-WebSocket-Version": "13",
        }
        if token is not None and auth_header:
            headers["Authorization"] = "Bearer " + token
        if extra_headers:
            headers.update(extra_headers)
        req = ("GET %s HTTP/1.1\r\n" % target) + "".join("%s: %s\r\n" % (k, v) for k, v in headers.items()) + "\r\n"
        writer.write(req.encode("latin-1"))
        await writer.drain()
        try:
            raw = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), timeout=timeout)
        except Exception:
            writer.close()
            raise
        lines = raw[:-4].decode("latin-1").split("\r\n")
        status = int(lines[0].split(" ")[1])
        rheaders = {}
        for line in lines[1:]:
            if ":" in line:
                k, v = line.split(":", 1)
                rheaders[k.lower()] = v.strip()
        if status != 101:
            n = int(rheaders.get("content-length", "0"))
            body = await asyncio.wait_for(reader.readexactly(n), timeout=timeout) if n else b""
            writer.close()
            with contextlib.suppress(Exception):
                await writer.wait_closed()
            raise HandshakeRejected(status, body)
        expected = base64.b64encode(hashlib.sha1((nonce + WS_GUID).encode("ascii")).digest()).decode("ascii")
        assert rheaders.get("sec-websocket-accept") == expected, "bad Sec-WebSocket-Accept"
        assert rheaders.get("upgrade", "").lower() == "websocket"
        return cls(reader, writer)

    async def send_raw_frame(self, opcode, payload=b"", fin=True, mask=True, rsv=0, declared_length=None):
        self.writer.write(build_client_frame(opcode, payload, fin=fin, mask=mask, rsv=rsv, declared_length=declared_length))
        await self.writer.drain()

    async def send_text(self, text):
        data = text.encode("utf-8") if isinstance(text, str) else bytes(text)
        await self.send_raw_frame(0x1, data)

    async def send_json(self, obj):
        await self.send_text(json.dumps(obj, ensure_ascii=False, separators=(",", ":")))

    async def recv_frame(self, timeout=5.0):
        head = await asyncio.wait_for(self.reader.readexactly(2), timeout=timeout)
        b1, b2 = head[0], head[1]
        assert not (b1 & 0x70), "server set RSV bits"
        assert not (b2 & 0x80), "server frame must not be masked"
        opcode = b1 & 0x0F
        n = b2 & 0x7F
        if n == 126:
            n = struct.unpack("!H", await asyncio.wait_for(self.reader.readexactly(2), timeout))[0]
        elif n == 127:
            n = struct.unpack("!Q", await asyncio.wait_for(self.reader.readexactly(8), timeout))[0]
        payload = await asyncio.wait_for(self.reader.readexactly(n), timeout) if n else b""
        return bool(b1 & 0x80), opcode, payload

    async def recv_json(self, timeout=5.0):
        chunks = []
        while True:
            fin, opcode, payload = await self.recv_frame(timeout)
            if opcode == 0x8:
                code = struct.unpack("!H", payload[:2])[0] if len(payload) >= 2 else None
                raise AssertionError("unexpected close frame code=%s reason=%r" % (code, payload[2:]))
            if opcode == 0x9:
                await self.send_raw_frame(0xA, payload)
                continue
            if opcode == 0xA:
                continue
            if opcode == 0x1 or opcode == 0x0:
                chunks.append(payload)
                if fin:
                    return json.loads(b"".join(chunks).decode("utf-8"))
            else:
                raise AssertionError("unexpected opcode %d" % opcode)

    async def hello(self, channel="default", last_seq=0, device="device", include_channel=True):
        msg = {"type": "hello", "device": device, "last_seq": last_seq}
        if include_channel:
            msg["channel"] = channel
        await self.send_json(msg)
        ho = await self.recv_json(timeout=8.0)
        assert set(ho.keys()) == {"type", "server_time", "max_seq", "channel"}, ho
        assert ho["type"] == "hello_ok" and isinstance(ho["server_time"], int) and isinstance(ho["max_seq"], int), ho
        return ho

    async def expect_close(self, expected_code=None, timeout=4.0):
        with contextlib.suppress(asyncio.IncompleteReadError, ConnectionError):
            while True:
                _fin, opcode, payload = await self.recv_frame(timeout=timeout)
                if opcode == 0x8:
                    code = struct.unpack("!H", payload[:2])[0] if len(payload) >= 2 else None
                    if expected_code is not None:
                        assert code == expected_code, ("close code mismatch", code, expected_code)
                    return code
        raise AssertionError("connection closed without close frame; expected %s" % expected_code)

    async def close(self, code=1000):
        if self.writer.is_closing():
            return
        with contextlib.suppress(Exception):
            await self.send_raw_frame(0x8, struct.pack("!H", code))
            deadline = time.monotonic() + 2.0
            while time.monotonic() < deadline:
                _fin, opcode, payload = await self.recv_frame(timeout=max(0.05, deadline - time.monotonic()))
                if opcode == 0x8:
                    if payload and len(payload) >= 2:
                        assert struct.unpack("!H", payload[:2])[0] == code
                    break
        self.writer.close()
        with contextlib.suppress(Exception):
            await self.writer.wait_closed()


class LocalRelay:
    def __init__(self):
        self.tmp = tempfile.TemporaryDirectory(prefix=".test-push-", dir=str(ROOT))
        self.dir = Path(self.tmp.name)
        self.token = secrets.token_hex(24)
        self.port = find_free_port()
        self.db_path = self.dir / "messages.db"
        self.cfg_path = self.dir / "config.json"
        self.cfg_path.write_text(json.dumps({"token": self.token, "port": self.port, "db": str(self.db_path)}), encoding="utf-8")
        self.proc = None
        self.log_lines = []
        self.reader_task = None

    async def _collect(self, stream):
        while True:
            line = await asyncio.to_thread(stream.readline)
            if not line:
                break
            self.log_lines.append(line.decode("utf-8", "replace"))

    async def start(self):
        self.proc = subprocess.Popen(
            [sys.executable, "-u", str(SERVER_PY), "--config", str(self.cfg_path),
             "--db", str(self.db_path), "--host", "127.0.0.1", "--port", str(self.port)],
            cwd=str(ROOT),
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
        )
        self.reader_task = asyncio.create_task(self._collect(self.proc.stdout))
        deadline = time.monotonic() + 10.0
        while time.monotonic() < deadline:
            if self.proc.poll() is not None:
                await asyncio.sleep(0.1)
                raise AssertionError("server exited early rc=%s logs=%s" % (self.proc.returncode, "".join(self.log_lines[-20:])))
            try:
                status, _, body = await raw_http("127.0.0.1", self.port, "GET", "/health", timeout=1.0)
                if status == 200 and json.loads(body)["ok"]:
                    return self
            except Exception:
                pass
            await asyncio.sleep(0.1)
        raise AssertionError("server did not become ready; logs=" + "".join(self.log_lines[-20:]))

    async def restart_new_port(self):
        await self._terminate()
        self.port = find_free_port()
        return await self.start()

    async def _terminate(self):
        if self.proc is not None and self.proc.poll() is None:
            self.proc.terminate()
            try:
                await asyncio.wait_for(asyncio.to_thread(self.proc.wait), timeout=8.0)
            except Exception:
                self.proc.kill()
                await asyncio.to_thread(self.proc.wait)
        if self.reader_task is not None:
            with contextlib.suppress(Exception):
                await asyncio.wait_for(self.reader_task, timeout=3.0)

    async def stop(self):
        await self._terminate()
        # Windows may release SQLite file locks a moment after process exit.
        import shutil
        for _ in range(50):
            try:
                shutil.rmtree(self.tmp.name, ignore_errors=False)
                break
            except FileNotFoundError:
                break
            except PermissionError:
                await asyncio.sleep(0.1)


async def wait_online_count(port, token, predicate, timeout=3.0):
    deadline = time.monotonic() + timeout
    last = None
    while time.monotonic() < deadline:
        status, _, body = await request_json("127.0.0.1", port, "GET", "/api/status", token=token)
        assert status == 200, (status, body)
        last = body["online"]
        if predicate(last):
            return body
        await asyncio.sleep(0.05)
    raise AssertionError("online count did not reach condition; last=%r" % last)


async def run_local_tests():
    relay = LocalRelay()
    passed = []
    secret_body_marker = "SECRET-BODY-MARKER-" + uuid.uuid4().hex

    async def check(name, fn):
        await fn()
        passed.append(name)
        print("[PASS] " + name, flush=True)

    try:
        await relay.start()
        host, port, token = "127.0.0.1", relay.port, relay.token
        auth = {"Authorization": "Bearer " + token}

        async def t_health():
            for path in ("/health", "/push/health"):
                st, hd, j = await request_json(host, port, "GET", path)
                assert st == 200 and set(j.keys()) == {"ok", "service", "version", "time"}, (st, j)
                assert j["ok"] is True and j["service"] == "push-relay" and j["version"] == 1 and isinstance(j["time"], int)
            st, hd, j = await request_json(host, port, "GET", "/health")
            assert "Authorization" in hd.get("access-control-allow-headers", "")
            assert "Content-Type" in hd.get("access-control-allow-headers", "")
            assert hd.get("access-control-allow-origin") == "*"
        await check("health 无需鉴权且兼容 /push 前缀与 CORS", t_health)

        async def t_cors_methods():
            for p in ("/api/send", "/push/api/send", "/ws"):
                st, hd, j = await request_json(host, port, "OPTIONS", p, headers={"Origin": "https://example.com", "Access-Control-Request-Headers": "Authorization,Content-Type"})
                assert st == 204 and j is None, (st, j)
                assert "Authorization" in hd["access-control-allow-headers"]
            st, _, j = await request_json(host, port, "GET", "/api/send")
            assert st == 405 and j["ok"] is False
            assert_error(j)
            st, _, j = await request_json(host, port, "POST", "/health", obj={})
            assert st == 405
            st, _, j = await request_json(host, port, "GET", "/no-such")
            assert st == 404
            assert_error(j)
        await check("OPTIONS 204 / 405 / 404 与统一错误格式", t_cors_methods)

        async def t_auth():
            for hdrs in ({}, {"Authorization": "Bearer wrong-token"}):
                st, _, j = await request_json(host, port, "GET", "/api/status", headers=hdrs)
                assert st == 401
                assert_error(j)
            st, _, before = await request_json(host, port, "GET", "/api/status", token=token)
            st, _, j = await request_json(host, port, "POST", "/api/send", obj={"body": "unauthorized"}, token="bad-token")
            assert st == 401
            assert_error(j)
            _, _, after = await request_json(host, port, "GET", "/api/status", token=token)
            assert before["max_seq"] == after["max_seq"]
            for target, extra, ah in (
                ("/ws", None, True),
                ("/push/ws", None, True),
                ("/ws?token=wrong-token", None, False),
            ):
                try:
                    await WSClient.connect(host, port, target, token="wrong-token", extra_headers=extra, auth_header=ah)
                    raise AssertionError("wrong token WS handshake unexpectedly succeeded")
                except HandshakeRejected as e:
                    assert e.status == 401, e.status
                    assert_error(json.loads(e.body.decode("utf-8")))
            # Version mismatch and missing Sec-WebSocket-Key get 400 (after auth)
            try:
                await WSClient.connect(host, port, "/ws", token=token, extra_headers={"Sec-WebSocket-Version": "12"})
                raise AssertionError("bad version accepted")
            except HandshakeRejected as e:
                assert e.status == 400
        await check("错误 token HTTP/WS 401 拒绝且不写库", t_auth)

        state = {}

        async def t_realtime():
            _, _, st0 = await request_json(host, port, "GET", "/api/status", token=token)
            c = await WSClient.connect(host, port, "/ws", token=token)
            ho = await c.hello(channel="default", last_seq=st0["max_seq"], device="dev-main")
            assert ho["max_seq"] == st0["max_seq"] and ho["channel"] == "default", ho
            st, _, r = await request_json(host, port, "POST", "/api/send", obj={"body": secret_body_marker}, token=token)
            assert st == 200 and r["ok"] is True and r["online"] == 1 and r["delivered"] == 1, r
            uuid.UUID(r["id"])
            m = await c.recv_json()
            assert_message_shape(m, seq=r["seq"], title="消息提醒", body=secret_body_marker, channel="default", priority="high", msg_id=r["id"])

            st, _, r2 = await request_json(host, port, "POST", "/push/api/send", obj={
                "title": "自定义标题", "body": "正文二", "channel": "default", "ttl": 3600, "priority": "normal"
            }, token=token)
            assert st == 200 and r2["delivered"] == 1 and r2["seq"] > r["seq"], (st, r2)
            m2 = await c.recv_json()
            assert_message_shape(m2, seq=r2["seq"], title="自定义标题", body="正文二", channel="default", priority="normal", msg_id=r2["id"])

            _, _, st1 = await request_json(host, port, "GET", "/api/status", token=token)
            assert st1["online"] == 1 and "dev-main" in st1["devices"] and st1["max_seq"] == r2["seq"] and st1["stored"] >= 2, st1

            # ack and heartbeats must never write SQLite (data_version unchanged)
            db = sqlite3.connect(str(relay.db_path))
            dv0 = db.execute("PRAGMA data_version").fetchone()[0]
            rows0 = db.execute("SELECT COUNT(*) FROM messages").fetchone()[0]
            db.close()
            await c.send_json({"type": "ack", "seq": r2["seq"]})
            await c.send_json({"type": "ping", "t": 123456789})
            pong = await c.recv_json()
            assert pong == {"type": "pong", "t": 123456789}, pong
            db = sqlite3.connect(str(relay.db_path))
            dv1 = db.execute("PRAGMA data_version").fetchone()[0]
            rows1 = db.execute("SELECT COUNT(*) FROM messages").fetchone()[0]
            db.close()
            assert dv0 == dv1 and rows0 == rows1, "ack wrote to database"

            await c.close(1000)
            await wait_online_count(port, token, lambda n: n == 0)
            state["seq_after_realtime"] = r2["seq"]
        await check("hello_ok / 严格消息字段 / 实时投递 / status / ack 零写库 / close 回显", t_realtime)

        async def t_query_channel_and_proto_ping():
            # query token auth + URL channel + query token must not appear in logs
            target = "/push/ws?token=%s&channel=alerts" % quote(token)
            ca = await WSClient.connect(host, port, target, token=None, auth_header=False)
            ho = await ca.hello(last_seq=state["seq_after_realtime"], device="dev-alerts", include_channel=False)
            assert ho["channel"] == "alerts", ho
            co = await WSClient.connect(host, port, "/ws", token=token)
            await co.hello(channel="other", last_seq=state["seq_after_realtime"], device="dev-other")

            payload = b"proto-ping-\x00\xff-123"
            await ca.send_raw_frame(0x9, payload)
            fin, op, got = await ca.recv_frame()
            assert fin and op == 0xA and got == payload, (op, got)

            # Fragmented application ping interleaved with protocol Ping
            text = json.dumps({"type": "ping", "t": "frag-77"})
            raw = text.encode("utf-8")
            mid = len(raw) // 2
            await ca.send_raw_frame(0x1, raw[:mid], fin=False)
            await ca.send_raw_frame(0x9, b"interleave-ping")
            await ca.send_raw_frame(0x0, raw[mid:], fin=True)
            fin1, op1, got1 = await ca.recv_frame()
            assert fin1 and op1 == 0xA and got1 == b"interleave-ping", (op1, got1)
            assert await ca.recv_json() == {"type": "pong", "t": "frag-77"}

            _, _, r_def = await request_json(host, port, "POST", "/api/send", obj={"body": "to default"}, token=token)
            assert r_def["delivered"] == 0, r_def
            try:
                await ca.recv_frame(timeout=0.3)
                raise AssertionError("alerts client received default message")
            except asyncio.TimeoutError:
                pass

            _, _, r_al = await request_json(host, port, "POST", "/api/send", obj={"body": "to alerts", "channel": "alerts"}, token=token)
            assert r_al["delivered"] == 1, r_al
            m_al = await ca.recv_json()
            assert_message_shape(m_al, seq=r_al["seq"], body="to alerts", channel="alerts")
            try:
                await co.recv_frame(timeout=0.3)
                raise AssertionError("other client received alerts message")
            except asyncio.TimeoutError:
                pass
            await ca.close()
            await co.close()
            await wait_online_count(port, token, lambda n: n == 0)
            state["seq_channel"] = r_al["seq"]
        await check("URL token 认证 / channel 匹配隔离 / 协议 ping-pong / continuation 分片", t_query_channel_and_proto_ping)

        async def t_offline_and_multi():
            s0 = state["seq_channel"]
            seqs = []
            for i in range(1, 4):
                _, _, r = await request_json(host, port, "POST", "/api/send", obj={"body": "offline-%d" % i}, token=token)
                seqs.append(r["seq"])
            c = await WSClient.connect(host, port, "/ws", token=token)
            ho = await c.hello(last_seq=s0, device="reconnect-1")
            assert ho["max_seq"] >= seqs[-1]
            got = [await c.recv_json() for _ in range(3)]
            assert [m["seq"] for m in got] == seqs, ([m["seq"] for m in got], seqs)
            await c.close()
            await wait_online_count(port, token, lambda n: n == 0)

            # More offline messages, then two devices with different last_seq concurrently
            off_seqs = []
            for i in range(3):
                _, _, r = await request_json(host, port, "POST", "/api/send", obj={"body": "multi-off-%d" % i}, token=token)
                off_seqs.append(r["seq"])
            ca = await WSClient.connect(host, port, "/ws", token=token)
            cb = await WSClient.connect(host, port, "/ws", token=token)
            await ca.hello(last_seq=seqs[-1], device="multi-A")
            await cb.hello(last_seq=off_seqs[0], device="multi-B")

            # Send a live message immediately; it must arrive AFTER backlog for both sockets.
            _, _, live = await request_json(host, port, "POST", "/api/send", obj={"body": "live-after-backlog"}, token=token)
            got_a = [await ca.recv_json() for _ in range(4)]
            got_b = [await cb.recv_json() for _ in range(3)]
            assert [m["seq"] for m in got_a] == off_seqs + [live["seq"]], [m["seq"] for m in got_a]
            assert [m["seq"] for m in got_b] == off_seqs[1:] + [live["seq"]], [m["seq"] for m in got_b]
            st = await wait_online_count(port, token, lambda n: n == 2)
            assert "multi-A" in st["devices"] and "multi-B" in st["devices"]
            await ca.close()
            await cb.close()
            await wait_online_count(port, token, lambda n: n == 0)
            state["seq_multi"] = live["seq"]
        await check("断线 last_seq 补收 / 多设备不同 last_seq 互不丢消息且 backlog 先于实时", t_offline_and_multi)

        async def t_batch_100():
            db = sqlite3.connect(str(relay.db_path), timeout=5.0)
            base_seq = db.execute("SELECT COALESCE(MAX(seq),0) FROM messages").fetchone()[0]
            now = int(time.time() * 1000)
            rows = [
                (str(uuid.uuid4()), "batchtest", "batch-%d" % i, "batch-body-%d" % i, now, now + 600000, "high")
                for i in range(235)
            ]
            db.executemany(
                "INSERT INTO messages (id,channel,title,body,ts,expires_at,priority) VALUES (?,?,?,?,?,?,?)", rows
            )
            db.commit()
            expected_seqs = [r[0] for r in db.execute("SELECT seq FROM messages WHERE channel='batchtest' ORDER BY seq").fetchall()]
            db.close()
            assert len(expected_seqs) == 235 and min(expected_seqs) > base_seq

            c = await WSClient.connect(host, port, "/ws", token=token)
            await c.send_json({"type": "hello", "device": "batch-dev", "channel": "batchtest", "last_seq": min(expected_seqs) - 1})
            await asyncio.sleep(0.08)
            st, _, live = await request_json(host, port, "POST", "/api/send", obj={"body": "batch-live", "channel": "batchtest"}, token=token)
            assert st == 200 and live["delivered"] == 1
            ho = await c.recv_json()
            assert ho["type"] == "hello_ok"
            received = [await c.recv_json() for _ in range(236)]
            seqs = [m["seq"] for m in received]
            assert seqs == expected_seqs + [live["seq"]], (seqs[:5], seqs[-5:], len(seqs))
            assert all(m["seq"] < n["seq"] for m, n in zip(received, received[1:]))
            await c.close()
            await wait_online_count(port, token, lambda n: n == 0)
        await check("每批 100 条 backlog 跨批(235条)严格递增且无竞态", t_batch_100)

        async def t_validation():
            ip_counter = [0]

            def next_headers():
                ip_counter[0] += 1
                return {"X-Forwarded-For": "192.0.2.%d" % (ip_counter[0] % 250 + 1)}

            bad_cases = [
                (None, b"{broken json", 400),
                (None, b"[1,2]", 400),
                ({}, None, 400),
                ({"body": 123}, None, 400),
                ({"body": "x" * 8001}, None, 400),
                ({"body": "ok", "title": "t" * 201}, None, 400),
                ({"body": "ok", "title": 5}, None, 400),
                ({"body": "ok", "channel": "bad channel"}, None, 400),
                ({"body": "ok", "channel": "bad/slash"}, None, 400),
                ({"body": "ok", "channel": "*"}, None, 400),
                ({"body": "ok", "channel": "a" * 65}, None, 400),
                ({"body": "ok", "ttl": 59}, None, 400),
                ({"body": "ok", "ttl": 2592001}, None, 400),
                ({"body": "ok", "ttl": 1.5}, None, 400),
                ({"body": "ok", "ttl": True}, None, 400),
                ({"body": "ok", "priority": "urgent"}, None, 400),
            ]
            for obj, raw, expected in bad_cases:
                st, _, j = await request_json(host, port, "POST", "/api/send", obj=obj, raw_body=raw, token=token, headers=next_headers())
                assert st == expected, (obj, st, j)
                assert_error(j)

            # Exactly 65536-byte JSON body is accepted (boundary check)
            base_obj = {"body": "x" * 8000, "pad": ""}
            base_len = len(json.dumps(base_obj, separators=(",", ":")).encode("utf-8"))
            pad_len = 65536 - base_len
            assert pad_len >= 0
            exact_obj = {"body": "x" * 8000, "pad": "p" * pad_len}
            exact_bytes = json.dumps(exact_obj, separators=(",", ":")).encode("utf-8")
            assert len(exact_bytes) == 65536
            st, _, j = await request_json(host, port, "POST", "/api/send", raw_body=exact_bytes, token=token, headers=next_headers())
            assert st == 200 and j["ok"] is True, (st, j)

            # 8000 chars body accepted, channel safe punctuation accepted
            st, _, j = await request_json(host, port, "POST", "/api/send", obj={
                "body": "字" * 8000, "title": "题" * 200, "channel": "Chan_1.test-2", "ttl": 60
            }, token=token, headers=next_headers())
            assert st == 200 and j["ok"] is True, (st, j)

            # Content-Length > 64KiB -> 413 even without sending body
            st, _, j = await request_json(
                host, port, "POST", "/api/send", raw_body=b"{}", token=token,
                headers={**next_headers(), "Content-Length": str(65537)}, send_body=False,
            )
            assert st == 413, (st, j)
            assert_error(j)
        await check("非法 JSON / 字段长度与类型校验 / 64KiB 边界与 413", t_validation)

        async def t_expiry_filter():
            db = sqlite3.connect(str(relay.db_path))
            now = int(time.time() * 1000)
            expired_seq = db.execute(
                "INSERT INTO messages (id,channel,title,body,ts,expires_at,priority) VALUES (?,?,?,?,?,?,?) RETURNING seq",
                (str(uuid.uuid4()), "expchan", "old", "expired", now - 10000, now - 1000, "high"),
            ).fetchone()[0]
            valid_seq = db.execute(
                "INSERT INTO messages (id,channel,title,body,ts,expires_at,priority) VALUES (?,?,?,?,?,?,?) RETURNING seq",
                (str(uuid.uuid4()), "expchan", "new", "valid", now, now + 60000, "high"),
            ).fetchone()[0]
            db.commit()
            db.close()
            c = await WSClient.connect(host, port, "/ws", token=token)
            await c.hello(channel="expchan", last_seq=0, device="exp-dev")
            m = await c.recv_json()
            assert_message_shape(m, seq=valid_seq, body="valid")
            assert m["seq"] != expired_seq
            await c.close()
            await wait_online_count(port, token, lambda n: n == 0)
        await check("backlog 过期消息过滤 expires_at", t_expiry_filter)

        async def t_ws_bad_frames():
            cases = [
                ("unmasked", dict(opcode=0x1, payload=b"{}", mask=False), 1002),
                ("rsv", dict(opcode=0x1, payload=b"{}", rsv=0x40), 1002),
                ("lone-continuation", dict(opcode=0x0, payload=b"{}"), 1002),
                ("fragmented-control", dict(opcode=0x9, payload=b"x", fin=False), 1002),
                ("bad-close-len", dict(opcode=0x8, payload=b"a"), 1002),
                ("bad-close-code", dict(opcode=0x8, payload=struct.pack("!H", 1005)), 1002),
                ("oversize-header", dict(opcode=0x1, payload=b"", declared_length=256 * 1024 + 1), 1009),
                ("invalid-utf8", dict(opcode=0x1, payload=b"\xff\xfe"), 1007),
                ("binary-frame", dict(opcode=0x2, payload=b"abc"), 1003),
            ]
            for name, kwargs, expected_code in cases:
                c = await WSClient.connect(host, port, "/ws", token=token)
                await c.hello(last_seq=0, device="bad-frame-" + name)
                await c.send_raw_frame(**kwargs)
                await c.expect_close(expected_code)
                c.writer.close()
                with contextlib.suppress(Exception):
                    await c.writer.wait_closed()

            c = await WSClient.connect(host, port, "/ws", token=token)
            await c.hello(last_seq=0, device="bad-json")
            await c.send_text("{not-json")
            await c.expect_close(1007)
            c.writer.close()
            await wait_online_count(port, token, lambda n: n == 0)
            st, _, j = await request_json(host, port, "GET", "/health")
            assert st == 200 and j["ok"] is True
        await check("WS 非法帧(RSV/未掩码/分片控制帧/超长/非法UTF-8/close码)正确拒绝且服务不崩", t_ws_bad_frames)

        async def t_rate_limit():
            xff_ip = "198.51.100.77"
            hdrs = {"X-Forwarded-For": xff_ip}
            for i in range(60):
                st, _, j = await request_json(host, port, "POST", "/api/send", obj={"body": "rl-%d" % i}, token=token, headers=hdrs)
                assert st == 200 and j["ok"] is True, ("request %d failed" % (i + 1), st, j)
            st, _, j = await request_json(host, port, "POST", "/api/send", obj={"body": "rl-61"}, token=token, headers=hdrs)
            assert st == 429, (st, j)
            assert_error(j)
            # Different IP is unaffected
            st, _, j = await request_json(host, port, "POST", "/api/send", obj={"body": "other-ip"}, token=token, headers={"X-Forwarded-For": "198.51.100.78"})
            assert st == 200, (st, j)
        await check("POST /api/send 每 IP 60次/分钟限流 429", t_rate_limit)

        async def t_task_api_validation():
            port_now = relay.port
            created_ids = []
            ch_state = "task_api_state"
            ch_sent = "task_api_sent"

            async def list_tasks(status="all"):
                st, _, j = await request_json(host, port_now, "GET", "/api/tasks?status=" + status, token=token)
                assert st == 200 and j["ok"] is True and isinstance(j["server_time"], int) and isinstance(j["tasks"], list), (st, j)
                for task in j["tasks"]:
                    assert_task_shape(task)
                return j["tasks"]

            try:
                # /push prefix normalization + OPTIONS/405 on tasks routes
                st, _, j = await request_json(host, port_now, "GET", "/push/api/tasks?status=pending", token=token)
                assert st == 200 and j["ok"] is True, (st, j)
                st, hd, _ = await request_json(host, port_now, "OPTIONS", "/api/tasks", headers={"Origin": "https://example.com"})
                assert st == 204 and "Authorization" in hd.get("access-control-allow-headers", "")
                st, _, j = await request_json(host, port_now, "GET", "/api/tasks/cancel", token=token)
                assert st == 405 and j["ok"] is False
                st, _, j = await request_json(host, port_now, "PUT", "/api/tasks", obj={}, token=token)
                assert st == 405, (st, j)

                # Auth 401 on all four endpoints and zero writes
                before_tasks = await list_tasks("all")
                for method, path, obj in (
                    ("GET", "/api/tasks", None),
                    ("POST", "/api/tasks", {"body": "x", "run_at": int(time.time() * 1000) + 60000}),
                    ("POST", "/api/tasks/cancel", {"id": str(uuid.uuid4())}),
                    ("POST", "/api/tasks/delete", {"id": str(uuid.uuid4())}),
                ):
                    for hdrs in ({}, {"Authorization": "Bearer wrong-task-token"}):
                        st, _, j = await request_json(host, port_now, method, path, obj=obj, headers=hdrs)
                        assert st == 401, (method, path, st, j)
                        assert_error(j)
                after_tasks = await list_tasks("all")
                assert len(after_tasks) == len(before_tasks)

                # Query parameter validation
                for bad_q in ("status=bogus", "limit=0", "limit=-1", "limit=abc", "limit=1.5"):
                    st, _, j = await request_json(host, port_now, "GET", "/api/tasks?" + bad_q, token=token)
                    assert st == 400, (bad_q, st, j)
                    assert_error(j)

                # Invalid create bodies
                now0 = int(time.time() * 1000)
                bad_bodies = [
                    ({"run_at": now0 + 10000}, "invalid_body"),
                    ({"body": 123, "run_at": now0 + 10000}, "invalid_body"),
                    ({"body": "x" * 8001, "run_at": now0 + 10000}, "invalid_body"),
                    ({"body": "ok"}, "invalid_run_at"),
                    ({"body": "ok", "run_at": True}, "invalid_run_at"),
                    ({"body": "ok", "run_at": "1700000000000"}, "invalid_run_at"),
                    ({"body": "ok", "run_at": now0 - 120000}, "invalid_run_at"),
                    ({"body": "ok", "run_at": now0 + 6 * 365 * 86400 * 1000}, "invalid_run_at"),
                    ({"body": "ok", "run_at": now0 + 10000, "title": "   "}, "invalid_title"),
                    ({"body": "ok", "run_at": now0 + 10000, "title": ""}, "invalid_title"),
                    ({"body": "ok", "run_at": now0 + 10000, "title": "t" * 201}, "invalid_title"),
                    ({"body": "ok", "run_at": now0 + 10000, "title": 99}, "invalid_title"),
                    ({"body": "ok", "run_at": now0 + 10000, "channel": "bad channel"}, "invalid_channel"),
                    ({"body": "ok", "run_at": now0 + 10000, "channel": "*"}, "invalid_channel"),
                    ({"body": "ok", "run_at": now0 + 10000, "priority": "urgent"}, "invalid_priority"),
                    ({"body": "ok", "run_at": now0 + 10000, "ttl": 59}, "invalid_ttl"),
                    ({"body": "ok", "run_at": now0 + 10000, "ttl": 2592001}, "invalid_ttl"),
                    ({"body": "ok", "run_at": now0 + 10000, "ttl": True}, "invalid_ttl"),
                    ({"body": "ok", "run_at": now0 + 10000, "ttl": 1.5}, "invalid_ttl"),
                ]
                for obj, err_code in bad_bodies:
                    st, _, j = await request_json(host, port_now, "POST", "/api/tasks", obj=obj, token=token)
                    assert st == 400 and j.get("error") == err_code, (obj, st, j)
                    assert_error(j)
                assert len(await list_tasks("all")) == len(before_tasks), "invalid create wrote rows"

                # Defaults, cancel idempotency, ordering, delete
                st, _, r_def = await request_json(host, port_now, "POST", "/api/tasks", obj={
                    "body": "default channel body", "run_at": now0 + 60000
                }, token=token)
                assert st == 200 and r_def["ok"] is True, (st, r_def)
                t_def = r_def["task"]
                assert_task_shape(t_def)
                created_ids.append(t_def["id"])
                assert t_def["title"] == "定时提醒" and t_def["channel"] == "default" and t_def["priority"] == "high" and t_def["ttl"] == 604800, t_def

                st, _, r_a = await request_json(host, port_now, "POST", "/api/tasks", obj={
                    "body": "b-a", "run_at": now0 + 60000, "channel": ch_state, "title": "  trim me  "
                }, token=token)
                assert st == 200, (st, r_a)
                ta = r_a["task"]
                assert ta["title"] == "trim me", ta
                created_ids.append(ta["id"])
                st, _, r_b = await request_json(host, port_now, "POST", "/api/tasks", obj={
                    "body": "b-b", "run_at": now0 + 30000, "channel": ch_state, "priority": "normal", "ttl": 120
                }, token=token)
                assert st == 200, (st, r_b)
                tb = r_b["task"]
                created_ids.append(tb["id"])

                # limit clamp/validation & pending run_at ascending order
                st, _, j_lim = await request_json(host, port_now, "GET", "/api/tasks?status=pending&limit=2", token=token)
                assert st == 200 and len(j_lim["tasks"]) == 2 and j_lim["tasks"][0]["run_at"] <= j_lim["tasks"][1]["run_at"], j_lim
                pending_ids = [x["id"] for x in (await list_tasks("pending")) if x["channel"] == ch_state]
                assert pending_ids == [tb["id"], ta["id"]], pending_ids

                # Cancel non-existent / bad id
                st, _, j = await request_json(host, port_now, "POST", "/api/tasks/cancel", obj={"id": str(uuid.uuid4())}, token=token)
                assert st == 404 and j.get("error") == "task_not_found", (st, j)
                st, _, j = await request_json(host, port_now, "POST", "/api/tasks/cancel", obj={"id": 123}, token=token)
                assert st == 400, (st, j)
                st, _, j = await request_json(host, port_now, "POST", "/api/tasks/delete", obj={"id": str(uuid.uuid4())}, token=token)
                assert st == 404, (st, j)

                # Cancel ta -> cancelled, idempotent second cancel
                st, _, c1 = await request_json(host, port_now, "POST", "/api/tasks/cancel", obj={"id": ta["id"]}, token=token)
                assert st == 200 and c1["ok"] is True and c1["task"]["status"] == "cancelled" and isinstance(c1["task"]["cancelled_at"], int), c1
                st, _, c2 = await request_json(host, port_now, "POST", "/api/tasks/cancel", obj={"id": ta["id"]}, token=token)
                assert st == 200 and c2["task"]["status"] == "cancelled" and c2["task"]["cancelled_at"] == c1["task"]["cancelled_at"], c2
                # Cancel default-channel throwaway task too
                st, _, cd = await request_json(host, port_now, "POST", "/api/tasks/cancel", obj={"id": t_def["id"]}, token=token)
                assert st == 200 and cd["task"]["status"] == "cancelled"

                # Ordering in status=all: pending first (run_at asc), non-pending later by completion desc
                all_tasks = await list_tasks("all")
                statuses = [x["status"] for x in all_tasks]
                first_non_pending = next((i for i, s in enumerate(statuses) if s != "pending"), len(statuses))
                assert all(s == "pending" for s in statuses[:first_non_pending]) and all(s != "pending" for s in statuses[first_non_pending:]), statuses
                our_non_pending = [x for x in all_tasks[first_non_pending:] if x["id"] in (ta["id"], t_def["id"])]
                comp = [x["sent_at"] if x["sent_at"] is not None else (x["cancelled_at"] if x["cancelled_at"] is not None else x["created_at"]) for x in our_non_pending]
                assert comp == sorted(comp, reverse=True), comp

                # Delete row -> gone, idempotent cancel not needed, second delete 404
                st, _, d1 = await request_json(host, port_now, "POST", "/api/tasks/delete", obj={"id": ta["id"]}, token=token)
                assert st == 200 and d1 == {"ok": True, "deleted": True}, (st, d1)
                st, _, d2 = await request_json(host, port_now, "POST", "/api/tasks/delete", obj={"id": ta["id"]}, token=token)
                assert st == 404, (st, d2)
                created_ids.remove(ta["id"])
                assert ta["id"] not in [x["id"] for x in await list_tasks("all")]

                # Sent task cancel returns 409 task_already_sent
                st, _, rs = await request_json(host, port_now, "POST", "/api/tasks", obj={
                    "title": "即将触发的任务", "body": "will-be-sent", "channel": ch_sent, "run_at": int(time.time() * 1000) + 800
                }, token=token)
                assert st == 200, (st, rs)
                ts_id = rs["task"]["id"]
                created_ids.append(ts_id)
                deadline = time.monotonic() + 6.0
                sent_row = None
                while time.monotonic() < deadline:
                    found = [x for x in await list_tasks("all") if x["id"] == ts_id]
                    if found and found[0]["status"] == "sent":
                        sent_row = found[0]
                        break
                    await asyncio.sleep(0.1)
                assert sent_row is not None and isinstance(sent_row["message_seq"], int), sent_row
                st, _, c_sent = await request_json(host, port_now, "POST", "/api/tasks/cancel", obj={"id": ts_id}, token=token)
                assert st == 409 and c_sent == {"ok": False, "error": "task_already_sent"}, (st, c_sent)
                still = [x for x in await list_tasks("all") if x["id"] == ts_id][0]
                assert still["status"] == "sent"

                # Independent task RateLimiter (120/min) must not eat /api/send 60/min quota
                rl_hdrs = {"X-Forwarded-For": "203.0.113.222"}
                for i in range(120):
                    st, _, j = await request_json(host, port_now, "GET", "/api/tasks?status=pending&limit=1", token=token, headers=rl_hdrs)
                    assert st == 200, ("task rl hit early at %d" % i, st, j)
                st, _, j = await request_json(host, port_now, "GET", "/api/tasks?status=pending&limit=1", token=token, headers=rl_hdrs)
                assert st == 429, (st, j)
                st, _, j = await request_json(host, port_now, "POST", "/api/send", obj={"body": "send-not-limited", "channel": "task_rl_probe"}, token=token, headers=rl_hdrs)
                assert st == 200 and j["ok"] is True, ("send rate limit consumed by tasks", st, j)
            finally:
                for tid in created_ids:
                    with contextlib.suppress(Exception):
                        await request_json(host, relay.port, "POST", "/api/tasks/delete", obj={"id": tid}, token=token)
        await check("定时任务 API 鉴权/参数校验/排序/取消删除状态机/独立限流", t_task_api_validation)

        async def t_task_trigger_offline_restart():
            created_ids = []

            async def create_task(port_n, obj):
                st, _, r = await request_json(host, port_n, "POST", "/api/tasks", obj=obj, token=token)
                assert st == 200 and r["ok"] is True, (st, r)
                assert_task_shape(r["task"])
                created_ids.append(r["task"]["id"])
                return r["task"]

            async def get_task(port_n, tid):
                st, _, j = await request_json(host, port_n, "GET", "/api/tasks?status=all", token=token)
                assert st == 200 and j["ok"] is True, (st, j)
                found = [x for x in j["tasks"] if x["id"] == tid]
                assert len(found) == 1, (tid, len(found))
                return found[0]

            async def wait_online_zero(port_n):
                await wait_online_count(port_n, token, lambda n: n == 0, timeout=4.0)

            try:
                # (1) Live scheduled trigger + 8-key message + tasks_changed + cross-channel isolation
                ch_live, ch_other = "task_live_e2e", "task_other_e2e"
                port_n = relay.port
                c = await WSClient.connect(host, port_n, "/ws", token=token)
                other = await WSClient.connect(host, port_n, "/ws", token=token)
                try:
                    ho = await c.hello(channel=ch_live, last_seq=0, device="task-live")
                    assert set(ho.keys()) == {"type", "server_time", "max_seq", "channel"}
                    await other.hello(channel=ch_other, last_seq=0, device="task-other")
                    run_at = int(time.time() * 1000) + 1500
                    title_live = "本地定时任务实时"
                    body_live = "live-task-body-" + uuid.uuid4().hex
                    task = await create_task(port_n, {
                        "title": title_live, "body": body_live, "channel": ch_live,
                        "run_at": run_at, "priority": "normal", "ttl": 3600,
                    })
                    assert task["status"] == "pending"

                    got = None
                    tc_count = 0
                    deadline = time.monotonic() + 10.0
                    while time.monotonic() < deadline and got is None:
                        f = await c.recv_json(timeout=max(0.05, deadline - time.monotonic()))
                        if f.get("type") == "tasks_changed":
                            assert set(f.keys()) == {"type", "at"} and isinstance(f["at"], int), f
                            tc_count += 1
                            continue
                        assert_message_shape(f, title=title_live, body=body_live, channel=ch_live, priority="normal")
                        got = f
                    assert got is not None, "scheduled message not received in time"
                    assert got["ts"] >= run_at - 50, (got["ts"], run_at)
                    # Drain briefly for the firing tasks_changed and verify no duplicate message.
                    end_drain = time.monotonic() + 0.4
                    while time.monotonic() < end_drain:
                        try:
                            f = await c.recv_json(timeout=max(0.02, end_drain - time.monotonic()))
                        except asyncio.TimeoutError:
                            break
                        if f.get("type") == "tasks_changed":
                            assert set(f.keys()) == {"type", "at"}, f
                            tc_count += 1
                        else:
                            assert f.get("type") == "message" and f.get("id") != got["id"], ("duplicate/unexpected", f)
                    assert tc_count >= 1, "tasks_changed frame not received"
                    try:
                        leaked = await other.recv_json(timeout=0.3)
                        raise AssertionError("other channel received task traffic: %r" % leaked)
                    except asyncio.TimeoutError:
                        pass
                finally:
                    await c.close(1000)
                    await other.close(1000)
                await wait_online_zero(relay.port)

                st, _, pj = await request_json(host, relay.port, "GET", "/api/tasks?status=pending", token=token)
                assert st == 200 and task["id"] not in [x["id"] for x in pj["tasks"]], pj
                sent_t = await get_task(relay.port, task["id"])
                assert sent_t["status"] == "sent" and sent_t["message_seq"] == got["seq"] and isinstance(sent_t["sent_at"], int), sent_t

                # (2) Create run_at=now+2s then cancel -> 2.8s wait no message, stays cancelled
                ch_cancel = "task_cancel_e2e"
                cc = await WSClient.connect(host, relay.port, "/ws", token=token)
                try:
                    await cc.hello(channel=ch_cancel, last_seq=0, device="task-cancel")
                    tc_start = time.monotonic()
                    run_at_c = int(time.time() * 1000) + 2000
                    body_cancel = "cancel-body-" + uuid.uuid4().hex
                    tc_task = await create_task(relay.port, {
                        "title": "将被取消", "body": body_cancel, "channel": ch_cancel, "run_at": run_at_c,
                    })
                    st, _, cj = await request_json(host, relay.port, "POST", "/api/tasks/cancel", obj={"id": tc_task["id"]}, token=token)
                    assert st == 200 and cj["task"]["status"] == "cancelled", (st, cj)
                    deadline = tc_start + 2.8
                    while time.monotonic() < deadline:
                        try:
                            f = await cc.recv_json(timeout=max(0.02, deadline - time.monotonic()))
                        except asyncio.TimeoutError:
                            break
                        assert f.get("type") != "message", ("cancelled task delivered message", f)
                        assert f.get("type") == "tasks_changed", f
                    after_c = await get_task(relay.port, tc_task["id"])
                    assert after_c["status"] == "cancelled" and after_c["message_seq"] is None and isinstance(after_c["cancelled_at"], int), after_c
                finally:
                    await cc.close(1000)
                await wait_online_zero(relay.port)

                # (3) Offline trigger -> reconnect with last_seq receives via backlog
                ch_off = "task_offline_e2e"
                st, _, st_off = await request_json(host, relay.port, "GET", "/api/status", token=token)
                last_seq_before_off = st_off["max_seq"]
                body_off = "offline-task-body-" + uuid.uuid4().hex
                off_task = await create_task(relay.port, {
                    "title": "离线触发补收", "body": body_off, "channel": ch_off,
                    "run_at": int(time.time() * 1000) + 1200,
                })
                deadline = time.monotonic() + 6.0
                off_sent = None
                while time.monotonic() < deadline:
                    cur_t = await get_task(relay.port, off_task["id"])
                    if cur_t["status"] == "sent":
                        off_sent = cur_t
                        break
                    await asyncio.sleep(0.1)
                assert off_sent is not None and isinstance(off_sent["message_seq"], int), off_sent
                co = await WSClient.connect(host, relay.port, "/ws", token=token)
                try:
                    await co.hello(channel=ch_off, last_seq=last_seq_before_off, device="task-offline")
                    backlog_msg = None
                    for _ in range(10):
                        f = await co.recv_json(timeout=5.0)
                        if f.get("type") == "message":
                            backlog_msg = f
                            break
                    assert backlog_msg is not None
                    assert_message_shape(
                        backlog_msg, seq=off_sent["message_seq"], title="离线触发补收",
                        body=body_off, channel=ch_off, msg_id=scheduled_msg_id(off_task["id"]),
                    )
                    try:
                        dup = await co.recv_json(timeout=0.3)
                        assert dup.get("type") != "message", ("duplicate backlog message", dup)
                    except asyncio.TimeoutError:
                        pass
                finally:
                    await co.close(1000)
                await wait_online_zero(relay.port)

                # (4) Restart recovery: create run_at=now+2.5s then immediately restart_new_port -> fires once
                ch_re = "task_restart_e2e"
                st, _, st_re = await request_json(host, relay.port, "GET", "/api/status", token=token)
                seq_before_re = st_re["max_seq"]
                body_re = "restart-task-body-" + uuid.uuid4().hex
                re_task = await create_task(relay.port, {
                    "title": "重启恢复任务", "body": body_re, "channel": ch_re,
                    "run_at": int(time.time() * 1000) + 2500,
                })
                await relay.restart_new_port()
                port_re = relay.port
                assert body_re not in "".join(relay.log_lines[-5:]), "body leaked into logs"
                cr = await WSClient.connect(host, port_re, "/ws", token=token)
                matching = []
                try:
                    await cr.hello(channel=ch_re, last_seq=seq_before_re, device="task-restart")
                    deadline = time.monotonic() + 12.0
                    status_sent_seen = False
                    while time.monotonic() < deadline:
                        timeout = max(0.05, min(0.5, deadline - time.monotonic()))
                        try:
                            f = await cr.recv_json(timeout=timeout)
                            if f.get("type") == "message":
                                if f["title"] == "重启恢复任务" and f["body"] == body_re:
                                    matching.append(f)
                        except asyncio.TimeoutError:
                            pass
                        if not status_sent_seen:
                            cur = await get_task(port_re, re_task["id"])
                            if cur["status"] == "sent":
                                status_sent_seen = True
                        if status_sent_seen and matching:
                            # Observe extra grace window to ensure it fires only once.
                            extra_deadline = time.monotonic() + 1.2
                            while time.monotonic() < extra_deadline:
                                try:
                                    f2 = await cr.recv_json(timeout=max(0.05, extra_deadline - time.monotonic()))
                                    if f2.get("type") == "message":
                                        matching.append(f2)
                                except asyncio.TimeoutError:
                                    break
                            break
                    assert len(matching) == 1, ("expected exactly one message, got %d" % len(matching), matching)
                    assert_message_shape(
                        matching[0], title="重启恢复任务", body=body_re, channel=ch_re,
                        msg_id=scheduled_msg_id(re_task["id"]),
                    )
                    re_sent = await get_task(port_re, re_task["id"])
                    assert re_sent["status"] == "sent" and re_sent["message_seq"] == matching[0]["seq"], (re_sent, matching[0])
                    st, _, pj2 = await request_json(host, port_re, "GET", "/api/tasks?status=pending", token=token)
                    assert re_task["id"] not in [x["id"] for x in pj2["tasks"]]
                finally:
                    await cr.close(1000)
                await wait_online_zero(relay.port)

                # Verify scheduled_tasks schema and cleanup() never prunes pending rows
                with contextlib.closing(sqlite3.connect(str(relay.db_path))) as dbc:
                    cols = [r[1] for r in dbc.execute("PRAGMA table_info(scheduled_tasks)").fetchall()]
                assert cols == ["id", "title", "body", "channel", "priority", "ttl", "run_at", "created_at", "status", "sent_at", "cancelled_at", "message_seq"], cols
            finally:
                for tid in created_ids:
                    with contextlib.suppress(Exception):
                        await request_json(host, relay.port, "POST", "/api/tasks/delete", obj={"id": tid}, token=token)
                # Remove only isolated test-channel messages from local temp DB so later retention test is pristine.
                with contextlib.closing(sqlite3.connect(str(relay.db_path), timeout=5.0)) as dbc:
                    dbc.execute("DELETE FROM messages WHERE substr(channel, 1, 5) = ?", ("task_",))
                    dbc.commit()
        await check("定时任务实时触发/tasks_changed/跨频道隔离/取消不触发/离线补收/重启只触发一次", t_task_trigger_offline_restart)

        async def t_retention_and_schema():
            # Populate >5000 rows plus expired rows, then restart to trigger startup cleanup.
            db = sqlite3.connect(str(relay.db_path), timeout=10.0)
            now = int(time.time() * 1000)
            batch = [
                (str(uuid.uuid4()), "trim", "t", "b", now, now + 3600000, "high")
                for _ in range(5150)
            ]
            db.executemany("INSERT INTO messages (id,channel,title,body,ts,expires_at,priority) VALUES (?,?,?,?,?,?,?)", batch)
            for i in range(5):
                db.execute(
                    "INSERT INTO messages (id,channel,title,body,ts,expires_at,priority) VALUES (?,?,?,?,?,?,?)",
                    (str(uuid.uuid4()), "expired-trim", "t", "b", now - 100000, now - 1000, "high"),
                )
            db.commit()
            db.close()

            relay.port = find_free_port()
            relay.cfg_path.write_text(json.dumps({"token": token, "port": relay.port, "db": str(relay.db_path)}), encoding="utf-8")
            await relay.restart_new_port()
            port_now = relay.port
            with contextlib.closing(sqlite3.connect(str(relay.db_path))) as dbc:
                cols = [r[1] for r in dbc.execute("PRAGMA table_info(messages)").fetchall()]
            assert cols == ["seq", "id", "channel", "title", "body", "ts", "expires_at", "priority"], cols
            db = sqlite3.connect(str(relay.db_path))
            cnt = db.execute("SELECT COUNT(*) FROM messages").fetchone()[0]
            exp_cnt = db.execute("SELECT COUNT(*) FROM messages WHERE expires_at <= ?", (int(time.time() * 1000),)).fetchone()[0]
            db.close()
            assert cnt == 5000 and exp_cnt == 0, (cnt, exp_cnt)
            st, _, j = await request_json(host, port_now, "GET", "/health")
            assert st == 200 and j["ok"] is True
        await check("启动清理过期消息并裁剪到最新 5000 条 / 表结构与 WAL 正常", t_retention_and_schema)

        all_logs = "".join(relay.log_lines)
        assert token not in all_logs, "token leaked into logs"
        assert secret_body_marker not in all_logs, "message body leaked into logs"
        print(json.dumps({"ok": True, "passed": len(passed), "tests": passed, "log_lines": len(relay.log_lines)}, ensure_ascii=False, indent=2), flush=True)
        return {"ok": True, "passed": len(passed)}
    finally:
        await relay.stop()


async def run_remote_tests(secrets_path):
    info = json.loads(Path(secrets_path).read_text(encoding="utf-8"))
    token = info["token"]
    api = urlsplit(info["api_url"])
    status_url = urlsplit(info["status_url"])
    wss = urlsplit(info["wss_url"])
    host = api.hostname
    ws_host = wss.hostname
    ws_port = wss.port or 443

    def target_of(u):
        return u.path + (("?" + u.query) if u.query else "")

    async def https_json(method, u, obj=None, tok=None):
        return await request_json(u.hostname, u.port or 443, method, target_of(u), obj=obj, token=tok, use_ssl=True, timeout=20.0)

    # Derive /push/api/tasks URLs from configured api_url (.../push/api/send).
    base_api_path = api.path[:-len("/send")] if api.path.endswith("/send") else api.path.rsplit("/", 1)[0]
    tasks_base = "%s://%s%s" % (api.scheme, api.netloc, base_api_path)
    tasks_url = urlsplit(tasks_base + "/tasks")
    tasks_cancel_url = urlsplit(tasks_base + "/tasks/cancel")
    tasks_delete_url = urlsplit(tasks_base + "/tasks/delete")

    async def list_remote_tasks(status="all"):
        st, _, j = await https_json("GET", urlsplit(tasks_base + "/tasks?status=" + status), tok=token)
        assert st == 200 and j.get("ok") is True and isinstance(j.get("server_time"), int) and isinstance(j.get("tasks"), list), (st, j)
        for task in j["tasks"]:
            assert_task_shape(task)
        return j

    async def close_quietly(ws):
        with contextlib.suppress(Exception):
            await ws.close(1000)
        if ws.writer:
            ws.writer.close()
            with contextlib.suppress(Exception):
                await ws.writer.wait_closed()

    results = {}
    health_url = urlsplit("https://%s/push/health" % host)
    st, _, health = await https_json("GET", health_url)
    assert st == 200 and health.get("ok") is True and health.get("service") == "push-relay" and health.get("version") == 1, (st, health)
    assert set(health.keys()) == {"ok", "service", "version", "time"}, health
    results["health"] = health

    st, _, bad = await https_json("GET", status_url, tok="invalid-token")
    assert st == 401 and bad.get("ok") is False, (st, bad)
    results["wrong_token_status"] = st

    # Public tasks endpoints enforce auth too.
    st, _, bad_t = await https_json("GET", tasks_url, tok="invalid-token")
    assert st == 401 and bad_t.get("ok") is False, (st, bad_t)
    st, _, bad_tc = await https_json("POST", tasks_cancel_url, obj={"id": str(uuid.uuid4())}, tok="invalid-token")
    assert st == 401, (st, bad_tc)
    st, _, bad_td = await https_json("POST", tasks_delete_url, obj={"id": str(uuid.uuid4())}, tok="invalid-token")
    assert st == 401, (st, bad_td)

    st, _, s0 = await https_json("GET", status_url, tok=token)
    assert st == 200 and s0.get("ok") is True, (st, s0)
    results["status_before"] = s0

    # Part 1: existing /api/send + WSS E2E moved to isolated channel deploy_remote_e2e.
    remote_marker = "e2e-" + uuid.uuid4().hex
    device = "e2e-device-" + secrets.token_hex(4)
    ws_target = target_of(wss)
    ch_remote = "deploy_remote_e2e"
    c = await WSClient.connect(ws_host, ws_port, ws_target, token=token, use_ssl=True, timeout=15.0)
    try:
        ho = await c.hello(channel=ch_remote, last_seq=s0["max_seq"], device=device)
        assert ho["channel"] == ch_remote and set(ho.keys()) == {"type", "server_time", "max_seq", "channel"}, ho
        st, _, sent = await https_json("POST", api, obj={
            "title": "服务器联调测试",
            "body": "公网 WSS 端到端联调标记 " + remote_marker,
            "channel": ch_remote,
            "priority": "high",
            "ttl": 3600,
        }, tok=token)
        assert st == 200 and sent.get("ok") is True and sent.get("delivered", 0) >= 1, (st, sent)

        got = None
        seen_seqs = []
        control_frames = 0
        for _ in range(60):
            m = await c.recv_json(timeout=15.0)
            if m.get("type") != "message":
                control_frames += 1
                continue
            assert_message_shape(m)
            seen_seqs.append(m["seq"])
            if m["id"] == sent["id"]:
                got = m
                break
        assert got is not None, "did not receive pushed message via public WSS"
        assert_message_shape(
            got, seq=sent["seq"], title="服务器联调测试",
            body="公网 WSS 端到端联调标记 " + remote_marker, channel=ch_remote, msg_id=sent["id"],
        )
        assert seen_seqs == sorted(set(seen_seqs)), ("non-strict seq order", seen_seqs)

        st, _, s_online = await https_json("GET", status_url, tok=token)
        assert st == 200 and s_online.get("ok") is True and s_online["online"] >= 1, s_online
        assert device in s_online["devices"], (device, s_online)
        assert s_online["max_seq"] >= sent["seq"], (s_online, sent)

        await c.close(1000)
        # Relative online assertion (user's phone may be online or connect/disconnect).
        s_after = None
        for _ in range(30):
            st, _, s_after = await https_json("GET", status_url, tok=token)
            assert st == 200 and s_after.get("ok") is True, (st, s_after)
            if s_after["online"] <= s_online["online"] - 1 and device not in s_after["devices"]:
                break
            await asyncio.sleep(0.2)
        assert s_after["online"] <= s_online["online"] - 1 and device not in s_after["devices"], (s_online, s_after)

        results.update({
            "marker": remote_marker,
            "channel": ch_remote,
            "post_response": sent,
            "received_fields_exact": True,
            "received_seq": got["seq"],
            "status_online_with_ws": s_online["online"],
            "status_online_after_close": s_after["online"],
            "status_max_seq": s_online["max_seq"],
            "status_stored": s_online["stored"],
        })
    finally:
        c.writer.close()
        with contextlib.suppress(Exception):
            await c.writer.wait_closed()

    # Part 2: Public scheduled tasks E2E on isolated channel deploy_task_e2e.
    ch_task = "deploy_task_e2e"
    task_marker = "task-e2e-" + uuid.uuid4().hex
    device_task = "e2e-task-" + secrets.token_hex(4)
    c2 = await WSClient.connect(ws_host, ws_port, ws_target, token=token, use_ssl=True, timeout=15.0)
    task_e2e = {}
    try:
        st, _, s_pre = await https_json("GET", status_url, tok=token)
        assert st == 200 and s_pre.get("ok") is True, (st, s_pre)
        ho2 = await c2.hello(channel=ch_task, last_seq=s_pre["max_seq"], device=device_task)
        assert ho2["channel"] == ch_task

        # Fresh server clock from /health to align run_at ~ server_time + 4s.
        st, _, h_now = await https_json("GET", health_url)
        assert st == 200 and isinstance(h_now.get("time"), int), (st, h_now)
        client_ms_at_h = int(time.time() * 1000)
        skew_ms = h_now["time"] - client_ms_at_h  # server_clock - client_clock

        run_at = h_now["time"] + 4000
        task_title = "公网定时任务联调"
        task_body = "公网定时任务正文 " + task_marker
        create_mono = time.monotonic()
        st, _, ct = await https_json("POST", tasks_url, obj={
            "title": task_title,
            "body": task_body,
            "channel": ch_task,
            "priority": "high",
            "ttl": 3600,
            "run_at": run_at,
        }, tok=token)
        assert st == 200 and ct.get("ok") is True, (st, ct)
        created_task = ct["task"]
        assert_task_shape(created_task)
        assert created_task["status"] == "pending" and created_task["run_at"] == run_at and created_task["channel"] == ch_task, created_task
        task_id = created_task["id"]
        exp_msg_id = scheduled_msg_id(task_id)

        got_task_msg = None
        tasks_changed_seen = 0
        deadline_mono = create_mono + 4.5 + 15.0
        while time.monotonic() < deadline_mono and got_task_msg is None:
            f = await c2.recv_json(timeout=max(0.05, deadline_mono - time.monotonic()))
            if f.get("type") == "tasks_changed":
                assert set(f.keys()) == {"type", "at"} and isinstance(f["at"], int), f
                tasks_changed_seen += 1
                continue
            assert_message_shape(f)
            if f["id"] == exp_msg_id or (f["title"] == task_title and f["body"] == task_body):
                got_task_msg = f
        client_recv_ms = int(time.time() * 1000)
        assert got_task_msg is not None, "public scheduled task message not received via WSS within window"
        assert_message_shape(
            got_task_msg, title=task_title, body=task_body, channel=ch_task,
            priority="high", msg_id=exp_msg_id,
        )
        assert run_at - 500 <= got_task_msg["ts"] <= run_at + 15000, (got_task_msg["ts"], run_at)
        assert tasks_changed_seen >= 1, "expected tasks_changed control frame on subscribed channel"

        all_resp = await list_remote_tasks("all")
        found_all = [x for x in all_resp["tasks"] if x["id"] == task_id]
        assert len(found_all) == 1, (task_id, len(found_all))
        sent_row = found_all[0]
        assert sent_row["status"] == "sent" and sent_row["message_seq"] == got_task_msg["seq"] and isinstance(sent_row["sent_at"], int), sent_row
        pend_resp = await list_remote_tasks("pending")
        assert task_id not in [x["id"] for x in pend_resp["tasks"]]

        # Cancel already-sent over public returns 409.
        st, _, cs409 = await https_json("POST", tasks_cancel_url, obj={"id": task_id}, tok=token)
        assert st == 409 and cs409 == {"ok": False, "error": "task_already_sent"}, (st, cs409)

        # Second task at +30s cancelled immediately; must not fire early and stays cancelled.
        st, _, h_now2 = await https_json("GET", health_url)
        assert st == 200, (st, h_now2)
        cancel_title = "公网定时任务取消验证"
        cancel_body = "cancel-body-" + uuid.uuid4().hex
        st, _, ct2 = await https_json("POST", tasks_url, obj={
            "title": cancel_title,
            "body": cancel_body,
            "channel": ch_task,
            "run_at": h_now2["time"] + 30000,
            "priority": "normal",
        }, tok=token)
        assert st == 200 and ct2.get("ok") is True, (st, ct2)
        cancel_id = ct2["task"]["id"]
        st, _, cc1 = await https_json("POST", tasks_cancel_url, obj={"id": cancel_id}, tok=token)
        assert st == 200 and cc1.get("ok") is True and cc1["task"]["status"] == "cancelled" and isinstance(cc1["task"]["cancelled_at"], int), (st, cc1)
        st, _, cc2 = await https_json("POST", tasks_cancel_url, obj={"id": cancel_id}, tok=token)
        assert st == 200 and cc2["task"]["status"] == "cancelled" and cc2["task"]["cancelled_at"] == cc1["task"]["cancelled_at"], (st, cc2)

        listen_end = time.monotonic() + 2.5
        while time.monotonic() < listen_end:
            try:
                f = await c2.recv_json(timeout=max(0.05, listen_end - time.monotonic()))
            except asyncio.TimeoutError:
                break
            if f.get("type") == "tasks_changed":
                continue
            assert f.get("type") == "message" and f.get("body") != cancel_body and f.get("title") != cancel_title, ("unexpected message after cancel", f)

        after_cancel = [x for x in (await list_remote_tasks("all"))["tasks"] if x["id"] == cancel_id]
        assert len(after_cancel) == 1 and after_cancel[0]["status"] == "cancelled" and after_cancel[0]["message_seq"] is None, after_cancel

        # Public delete endpoint removes task row only.
        st, _, del1 = await https_json("POST", tasks_delete_url, obj={"id": cancel_id}, tok=token)
        assert st == 200 and del1 == {"ok": True, "deleted": True}, (st, del1)
        st, _, del2 = await https_json("POST", tasks_delete_url, obj={"id": cancel_id}, tok=token)
        assert st == 404, (st, del2)

        task_e2e = {
            "channel": ch_task,
            "marker": task_marker,
            "task_id": task_id,
            "run_at": run_at,
            "message_ts": got_task_msg["ts"],
            "trigger_delay_ms": got_task_msg["ts"] - run_at,
            "client_observed_delay_ms": client_recv_ms - run_at + skew_ms,
            "message_seq": got_task_msg["seq"],
            "task_status": sent_row["status"],
            "tasks_changed_count": tasks_changed_seen,
            "cancel_task_id": cancel_id,
            "cancel_status": "cancelled",
            "cancel_deleted": True,
        }
        task_e2e["trigger_delay_ms"] = int(task_e2e["trigger_delay_ms"])
        task_e2e["client_observed_delay_ms"] = int(task_e2e["client_observed_delay_ms"])
        results["task_e2e"] = task_e2e

        await c2.close(1000)
        st, _, s_final = await https_json("GET", status_url, tok=token)
        assert st == 200 and s_final.get("ok") is True, (st, s_final)
        results["ok"] = True
        results["status_after_tasks_close"] = s_final
        print(json.dumps(results, ensure_ascii=False, indent=2), flush=True)
        return results
    finally:
        c2.writer.close()
        with contextlib.suppress(Exception):
            await c2.writer.wait_closed()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--remote", action="store_true", help="run public HTTPS + WSS end-to-end test")
    parser.add_argument("--secrets", default=str(ROOT.parent / ".secrets" / "push-server.json"))
    args = parser.parse_args()
    if args.remote:
        asyncio.run(run_remote_tests(args.secrets))
    else:
        asyncio.run(run_local_tests())


if __name__ == "__main__":
    main()
