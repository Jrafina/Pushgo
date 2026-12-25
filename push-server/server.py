#!/usr/bin/env python3
"""push-relay: single-file stdlib-only HTTP + RFC6455 WebSocket message relay."""

import argparse
import asyncio
import base64
import hashlib
import hmac
import ipaddress
import itertools
import json
import logging
import os
import re
import signal
import sqlite3
import struct
import sys
import time
import uuid
from collections import deque
from urllib.parse import parse_qs, unquote, urlsplit

MAX_HTTP_HEAD = 32 * 1024
MAX_BODY = 64 * 1024
MAX_WS_MESSAGE = 256 * 1024
MAX_BACKLOG = 5000
MAX_QUEUE = 10000
MAX_STORED = 5000
RATE_LIMIT = 60
RATE_WINDOW = 60.0
TASK_RATE_LIMIT = 120
MAX_PENDING_TASKS = 5000
TASK_RUN_AT_PAST_MS = 60 * 1000
TASK_RUN_AT_FUTURE_MS = 5 * 365 * 24 * 3600 * 1000
TASK_DEFAULT_TITLE = "定时提醒"
TASK_DEFAULT_TTL = 604800
TASK_SCHEDULER_BATCH = 50
TASK_FINISHED_MAX_AGE_MS = 30 * 86400 * 1000
TASK_FINISHED_KEEP = 2000
TASK_FIELDS = (
    "id", "title", "body", "channel", "priority", "ttl",
    "run_at", "created_at", "status", "sent_at", "cancelled_at", "message_seq",
)
SCHEDULED_MSG_NAMESPACE = uuid.NAMESPACE_URL
SCHEDULED_MSG_PREFIX = "pushgo-scheduled-task:"
HELLO_TIMEOUT = 15.0
IDLE_PING_AFTER = 300.0
IDLE_CLOSE_AFTER = 600.0
WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

CHANNEL_RE = re.compile(r"^[a-zA-Z0-9_.-]{1,64}$")
TOKEN_RE = re.compile(r"^[!#$%&'*+.^|\x60~0-9A-Za-z-]+$")
METHOD_RE = re.compile(r"^[A-Z]{3,16}$")

logger = logging.getLogger("push-relay")


class HttpError(Exception):
    def __init__(self, status, error, headers=None):
        super().__init__(error)
        self.status = status
        self.error = error
        self.headers = headers or {}


class FrameError(Exception):
    def __init__(self, code, reason):
        super().__init__(reason.decode("ascii", "replace"))
        self.code = code
        self.reason = reason


class PeerClosed(Exception):
    def __init__(self, payload):
        super().__init__("peer closed")
        self.payload = payload


def now_ms():
    return int(time.time() * 1000)


def json_bytes(obj):
    return json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def json_text(obj):
    return json.dumps(obj, ensure_ascii=False, separators=(",", ":"))


def reject_constant(value):
    raise ValueError("non-finite JSON number")


def token_equal(a, b):
    if not isinstance(a, str) or not isinstance(b, str):
        return False
    try:
        return hmac.compare_digest(a.encode("utf-8"), b.encode("utf-8"))
    except (UnicodeEncodeError, ValueError):
        return False


def valid_channel(channel, allow_wildcard=False):
    if not isinstance(channel, str) or len(channel) > 64:
        return False
    if allow_wildcard and channel == "*":
        return True
    return CHANNEL_RE.fullmatch(channel) is not None


def valid_close_code(code):
    return code in (1000, 1001, 1002, 1003, 1007, 1008, 1009, 1010, 1011, 1012, 1013, 1014) or (3000 <= code <= 4999)


def normalize_route(path):
    if path == "/push":
        return "/"
    if path.startswith("/push/"):
        return path[len("/push"):]
    return path


def http_response(status, obj=None, extra_headers=None, raw_body=None):
    reasons = {
        200: "OK", 204: "No Content", 400: "Bad Request", 401: "Unauthorized",
        404: "Not Found", 405: "Method Not Allowed", 409: "Conflict", 413: "Payload Too Large",
        429: "Too Many Requests", 500: "Internal Server Error",
        503: "Service Unavailable",
    }
    headers = {
        "Access-Control-Allow-Origin": "*",
        "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
        "Access-Control-Allow-Headers": "Authorization, Content-Type",
        "Connection": "close",
        "Cache-Control": "no-store",
    }
    if status != 204:
        body = raw_body if raw_body is not None else json_bytes(obj if obj is not None else {"ok": False, "error": "error"})
        headers["Content-Type"] = "application/json; charset=utf-8"
        headers["Content-Length"] = str(len(body))
    else:
        body = b""
    if extra_headers:
        headers.update(extra_headers)
    lines = ["HTTP/1.1 %d %s" % (status, reasons.get(status, "Error"))]
    lines.extend("%s: %s" % (k, v) for k, v in headers.items())
    return ("\r\n".join(lines) + "\r\n\r\n").encode("latin-1") + body


def encode_frame(opcode, payload=b"", fin=True):
    first = (0x80 if fin else 0) | opcode
    n = len(payload)
    if n < 126:
        header = struct.pack("!BB", first, n)
    elif n < 65536:
        header = struct.pack("!BBH", first, 126, n)
    else:
        header = struct.pack("!BBQ", first, 127, n)
    return header + payload


async def read_client_frame(reader):
    head = await reader.readexactly(2)
    b1, b2 = head[0], head[1]
    fin = bool(b1 & 0x80)
    if b1 & 0x70:
        raise FrameError(1002, b"rsv must be zero")
    opcode = b1 & 0x0F
    if opcode not in (0x0, 0x1, 0x2, 0x8, 0x9, 0xA):
        raise FrameError(1002, b"invalid opcode")
    if not (b2 & 0x80):
        raise FrameError(1002, b"client frame must be masked")
    is_control = opcode >= 0x8
    len7 = b2 & 0x7F
    if is_control:
        if not fin or len7 > 125:
            raise FrameError(1002, b"invalid control frame")
    n = len7
    if len7 == 126:
        n = struct.unpack("!H", await reader.readexactly(2))[0]
        if n < 126:
            raise FrameError(1002, b"non-minimal length")
    elif len7 == 127:
        n = struct.unpack("!Q", await reader.readexactly(8))[0]
        if n < 65536 or n >= (1 << 63):
            raise FrameError(1002, b"invalid 64-bit length")
    if not is_control and n > MAX_WS_MESSAGE:
        raise FrameError(1009, b"frame too large")
    mask = await reader.readexactly(4)
    payload = await reader.readexactly(n) if n else b""
    if n:
        repeated = (mask * ((n + 3) // 4))[:n]
        x = int.from_bytes(payload, "big") ^ int.from_bytes(repeated, "big")
        payload = x.to_bytes(n, "big")
    return fin, opcode, payload


class RateLimiter:
    def __init__(self, limit=RATE_LIMIT, window=RATE_WINDOW):
        self.limit = limit
        self.window = window
        self.buckets = {}

    def allow(self, key):
        now = time.monotonic()
        dq = self.buckets.get(key)
        if dq is None:
            dq = deque()
            self.buckets[key] = dq
        while dq and now - dq[0] >= self.window:
            dq.popleft()
        if len(dq) >= self.limit:
            return False
        dq.append(now)
        return True

    def prune(self):
        now = time.monotonic()
        stale = [k for k, dq in self.buckets.items() if not dq or now - dq[-1] >= self.window]
        for k in stale:
            self.buckets.pop(k, None)


class PushServer:
    def __init__(self, token, db_path):
        self.token = token
        self.db_path = db_path
        self.started_mono = time.monotonic()
        self.connections = {}
        self._conn_ids = itertools.count(1)
        self.limiter = RateLimiter()
        self.task_limiter = RateLimiter(limit=TASK_RATE_LIMIT, window=RATE_WINDOW)
        self.task_event = None
        self.total_acks = 0
        self.stopping = False
        db_dir = os.path.dirname(os.path.abspath(db_path))
        os.makedirs(db_dir, exist_ok=True)
        self.db = sqlite3.connect(db_path, timeout=5.0)
        self.db.execute("PRAGMA journal_mode=WAL")
        self.db.execute("PRAGMA synchronous=NORMAL")
        self.db.execute("PRAGMA busy_timeout=5000")
        self.db.execute(
            "CREATE TABLE IF NOT EXISTS messages ("
            "seq INTEGER PRIMARY KEY AUTOINCREMENT, "
            "id TEXT UNIQUE NOT NULL, "
            "channel TEXT NOT NULL, "
            "title TEXT NOT NULL, "
            "body TEXT NOT NULL, "
            "ts INTEGER NOT NULL, "
            "expires_at INTEGER NOT NULL, "
            "priority TEXT NOT NULL DEFAULT 'high')"
        )
        self.db.execute("CREATE INDEX IF NOT EXISTS idx_messages_channel_seq ON messages(channel, seq)")
        self.db.execute("CREATE INDEX IF NOT EXISTS idx_messages_expires_at ON messages(expires_at)")
        self.db.execute(
            "CREATE TABLE IF NOT EXISTS scheduled_tasks ("
            "id TEXT PRIMARY KEY, "
            "title TEXT NOT NULL, "
            "body TEXT NOT NULL, "
            "channel TEXT NOT NULL, "
            "priority TEXT NOT NULL DEFAULT 'high', "
            "ttl INTEGER NOT NULL, "
            "run_at INTEGER NOT NULL, "
            "created_at INTEGER NOT NULL, "
            "status TEXT NOT NULL DEFAULT 'pending', "
            "sent_at INTEGER, "
            "cancelled_at INTEGER, "
            "message_seq INTEGER)"
        )
        self.db.execute(
            "CREATE INDEX IF NOT EXISTS idx_scheduled_tasks_status_run_at ON scheduled_tasks(status, run_at)"
        )
        self.db.commit()
        self.cleanup()

    def cleanup(self):
        now = now_ms()
        try:
            self.db.execute("BEGIN IMMEDIATE")
            self.db.execute("DELETE FROM messages WHERE expires_at <= ?", (now,))
            cutoff_row = self.db.execute(
                "SELECT seq FROM messages ORDER BY seq DESC LIMIT 1 OFFSET ?", (MAX_STORED - 1,)
            ).fetchone()
            if cutoff_row is not None:
                self.db.execute("DELETE FROM messages WHERE seq < ?", (cutoff_row[0],))
            # Only finished tasks are aged/pruned here; pending tasks are never deleted.
            self.db.execute(
                "DELETE FROM scheduled_tasks WHERE status != 'pending' AND "
                "COALESCE(sent_at, cancelled_at, created_at) < ?",
                (now - TASK_FINISHED_MAX_AGE_MS,),
            )
            self.db.execute(
                "DELETE FROM scheduled_tasks WHERE status != 'pending' AND id NOT IN ("
                "SELECT id FROM scheduled_tasks WHERE status != 'pending' "
                "ORDER BY COALESCE(sent_at, cancelled_at, created_at) DESC, created_at DESC LIMIT ?)",
                (TASK_FINISHED_KEEP,),
            )
            self.db.commit()
            self.db.execute("PRAGMA wal_checkpoint(PASSIVE)")
        except Exception:
            self.db.rollback()
            raise

    def get_max_seq_and_count(self):
        row = self.db.execute("SELECT COALESCE(MAX(seq), 0), COUNT(*) FROM messages").fetchone()
        return int(row[0]), int(row[1])

    def next_conn_id(self):
        return next(self._conn_ids)

    async def cleanup_loop(self, stop_event):
        while not stop_event.is_set():
            try:
                await asyncio.wait_for(stop_event.wait(), timeout=3600.0)
            except asyncio.TimeoutError:
                try:
                    self.cleanup()
                    self.limiter.prune()
                    self.task_limiter.prune()
                    logger.info("cleanup done stored=%d online=%d", self.get_max_seq_and_count()[1], len(self.connections))
                except Exception as e:
                    logger.error("cleanup failed err=%s", type(e).__name__)

    def _bearer_ok(self, header_value):
        if not header_value:
            return False
        parts = header_value.strip().split(None, 1)
        return len(parts) == 2 and parts[0].lower() == "bearer" and token_equal(parts[1].strip(), self.token)

    @staticmethod
    def _client_ip(peer_ip, headers):
        try:
            if ipaddress.ip_address(peer_ip).is_loopback:
                xff = headers.get("x-forwarded-for", "")
                candidate = xff.split(",")[-1].strip()
                if candidate:
                    return str(ipaddress.ip_address(candidate))
        except ValueError:
            pass
        return peer_ip

    async def _read_request(self, reader):
        try:
            raw = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), timeout=15.0)
        except asyncio.LimitOverrunError:
            raise HttpError(400, "headers_too_large")
        except asyncio.TimeoutError:
            raise HttpError(400, "header_timeout")
        if len(raw) > MAX_HTTP_HEAD:
            raise HttpError(400, "headers_too_large")
        try:
            text = raw.decode("latin-1")
        except UnicodeDecodeError:
            raise HttpError(400, "bad_headers")
        parts = text.split("\r\n")
        if parts[-2:] != ["", ""] or any(line == "" or "\n" in line or "\r" in line for line in parts[:-2]):
            raise HttpError(400, "bad_headers")
        lines = parts[:-2]
        req_parts = lines[0].split(" ")
        if len(req_parts) != 3:
            raise HttpError(400, "bad_request_line")
        method, target, version = req_parts
        if not METHOD_RE.fullmatch(method) or version not in ("HTTP/1.1", "HTTP/1.0") or len(target) > 4096:
            raise HttpError(400, "bad_request_line")
        headers = {}
        if len(lines) - 1 > 100:
            raise HttpError(400, "too_many_headers")
        for line in lines[1:]:
            if line.startswith(" ") or line.startswith("\t") or ":" not in line:
                raise HttpError(400, "bad_header_line")
            name, value = line.split(":", 1)
            name_l = name.lower()
            if not TOKEN_RE.fullmatch(name):
                raise HttpError(400, "bad_header_name")
            value = value.strip()
            if name_l in ("content-length", "authorization", "sec-websocket-key", "sec-websocket-version") and name_l in headers:
                raise HttpError(400, "duplicate_header")
            headers[name_l] = (headers[name_l] + ", " + value) if name_l in headers else value
        try:
            parsed = urlsplit(target)
            path = unquote(parsed.path)
            query = parse_qs(parsed.query, keep_blank_values=True)
        except Exception:
            raise HttpError(400, "bad_target")
        if not path.startswith("/"):
            raise HttpError(400, "bad_target")
        return method, path, query, headers

    async def handle_client(self, reader, writer):
        peer = writer.get_extra_info("peername")
        peer_ip = str(peer[0]) if peer else "unknown"
        try:
            try:
                method, raw_path, query, headers = await self._read_request(reader)
            except HttpError as e:
                await self._write_http(writer, http_response(e.status, {"ok": False, "error": e.error}, e.headers))
                return
            except (asyncio.IncompleteReadError, ConnectionError, asyncio.TimeoutError):
                return
            route = normalize_route(raw_path)
            client_ip = self._client_ip(peer_ip, headers)
            try:
                if method == "OPTIONS":
                    await self._write_http(writer, http_response(204))
                    return
                if route == "/health":
                    if method != "GET":
                        raise HttpError(405, "method_not_allowed", {"Allow": "GET"})
                    await self._write_http(writer, http_response(200, {
                        "ok": True, "service": "push-relay", "version": 1, "time": now_ms()
                    }))
                    return
                if route == "/api/status":
                    if method != "GET":
                        raise HttpError(405, "method_not_allowed", {"Allow": "GET"})
                    if not self._bearer_ok(headers.get("authorization")):
                        raise HttpError(401, "unauthorized", {"WWW-Authenticate": "Bearer"})
                    max_seq, stored = self.get_max_seq_and_count()
                    devices = []
                    seen = set()
                    for conn in list(self.connections.values()):
                        d = conn.device
                        if d and d not in seen:
                            seen.add(d)
                            devices.append(d)
                            if len(devices) >= 50:
                                break
                    await self._write_http(writer, http_response(200, {
                        "ok": True,
                        "online": len(self.connections),
                        "devices": devices[:50],
                        "max_seq": max_seq,
                        "stored": stored,
                        "uptime_sec": max(0, int(time.monotonic() - self.started_mono)),
                    }))
                    return
                if route == "/api/send":
                    if method != "POST":
                        raise HttpError(405, "method_not_allowed", {"Allow": "POST"})
                    await self._handle_send(reader, writer, headers, client_ip)
                    return
                if route == "/api/tasks":
                    if method == "GET":
                        await self._handle_tasks_list(reader, writer, headers, query, client_ip)
                    elif method == "POST":
                        await self._handle_task_create(reader, writer, headers, client_ip)
                    else:
                        raise HttpError(405, "method_not_allowed", {"Allow": "GET, POST"})
                    return
                if route == "/api/tasks/cancel":
                    if method != "POST":
                        raise HttpError(405, "method_not_allowed", {"Allow": "POST"})
                    await self._handle_task_cancel(reader, writer, headers, client_ip)
                    return
                if route == "/api/tasks/delete":
                    if method != "POST":
                        raise HttpError(405, "method_not_allowed", {"Allow": "POST"})
                    await self._handle_task_delete(reader, writer, headers, client_ip)
                    return
                if route == "/ws":
                    if method != "GET":
                        raise HttpError(405, "method_not_allowed", {"Allow": "GET"})
                    await self._handle_ws(reader, writer, headers, query, raw_path, client_ip)
                    return
                raise HttpError(404, "not_found")
            except HttpError as e:
                await self._write_http(writer, http_response(e.status, {"ok": False, "error": e.error}, e.headers))
            except (asyncio.IncompleteReadError, ConnectionError, BrokenPipeError):
                pass
            except Exception as e:
                logger.error("http request failed method=%s route=%s err=%s", method, route, type(e).__name__)
                try:
                    await self._write_http(writer, http_response(500, {"ok": False, "error": "internal_error"}))
                except Exception:
                    pass
        finally:
            writer.close()
            try:
                await asyncio.wait_for(writer.wait_closed(), timeout=3.0)
            except Exception:
                pass

    async def _write_http(self, writer, data):
        writer.write(data)
        await writer.drain()

    def _check_task_auth_and_rate(self, headers, client_ip):
        if not self._bearer_ok(headers.get("authorization")):
            raise HttpError(401, "unauthorized", {"WWW-Authenticate": "Bearer"})
        if not self.task_limiter.allow(client_ip):
            raise HttpError(429, "rate_limited")

    async def _read_json_body(self, reader, headers):
        te = headers.get("transfer-encoding", "").lower().strip()
        if te and te != "identity":
            raise HttpError(400, "unsupported_transfer_encoding")
        cl_raw = headers.get("content-length")
        if cl_raw is None or not cl_raw.strip().isdigit():
            raise HttpError(400, "invalid_content_length")
        content_length = int(cl_raw.strip())
        if content_length > MAX_BODY:
            raise HttpError(413, "payload_too_large")
        try:
            raw_body = await asyncio.wait_for(reader.readexactly(content_length), timeout=20.0)
        except asyncio.TimeoutError:
            raise HttpError(400, "body_timeout")
        try:
            data = json.loads(raw_body.decode("utf-8"), parse_constant=reject_constant)
        except (UnicodeDecodeError, ValueError):
            raise HttpError(400, "invalid_json")
        if not isinstance(data, dict):
            raise HttpError(400, "json_object_required")
        return data

    def _insert_message_sync(self, channel, title, body, ttl, priority, msg_id=None, ts=None, commit=True):
        now = now_ms() if ts is None else int(ts)
        now_sec = now // 1000
        if msg_id is None:
            msg_id = str(uuid.uuid4())
        expires_at = (now_sec + int(ttl)) * 1000
        cur = self.db.execute(
            "INSERT INTO messages (id, channel, title, body, ts, expires_at, priority) VALUES (?, ?, ?, ?, ?, ?, ?)",
            (msg_id, channel, title, body, now, expires_at, priority),
        )
        seq = int(cur.lastrowid)
        if commit:
            self.db.commit()
        return {
            "type": "message",
            "seq": seq,
            "id": msg_id,
            "channel": channel,
            "title": title,
            "body": body,
            "ts": now,
            "priority": priority,
        }

    def _fanout_message(self, message):
        encoded = json_text(message)
        channel = message["channel"]
        delivered = 0
        for conn in list(self.connections.values()):
            if conn.closing or conn.queue is None:
                continue
            if conn.channel == channel or channel == "*":
                if conn.queue.qsize() > MAX_QUEUE:
                    asyncio.create_task(conn.shutdown(1013, b"slow consumer"))
                    continue
                try:
                    conn.queue.put_nowait(encoded)
                    delivered += 1
                except asyncio.QueueFull:
                    pass
        return delivered

    def _publish_message_sync(self, channel, title, body, ttl, priority):
        message = self._insert_message_sync(channel, title, body, ttl, priority, commit=True)
        delivered = self._fanout_message(message)
        return message, delivered

    def _fanout_tasks_changed(self, channel):
        encoded = json_text({"type": "tasks_changed", "at": now_ms()})
        notified = 0
        for conn in list(self.connections.values()):
            if conn.closing or conn.queue is None:
                continue
            if conn.channel == channel or conn.channel == "*":
                try:
                    conn.queue.put_nowait(encoded)
                    notified += 1
                except asyncio.QueueFull:
                    pass
        return notified

    def _wake_task_scheduler(self):
        if self.task_event is not None:
            self.task_event.set()

    @staticmethod
    def _row_to_task(row):
        if row is None:
            return None
        task = dict(zip(TASK_FIELDS, row))
        for k in ("ttl", "run_at", "created_at"):
            task[k] = int(task[k])
        for k in ("sent_at", "cancelled_at", "message_seq"):
            if task[k] is not None:
                task[k] = int(task[k])
        return task

    def _get_task_row(self, task_id):
        return self.db.execute(
            "SELECT " + ", ".join(TASK_FIELDS) + " FROM scheduled_tasks WHERE id = ?",
            (task_id,),
        ).fetchone()

    def _get_task_dict(self, task_id):
        return self._row_to_task(self._get_task_row(task_id))

    async def _handle_send(self, reader, writer, headers, client_ip):
        if not self._bearer_ok(headers.get("authorization")):
            raise HttpError(401, "unauthorized", {"WWW-Authenticate": "Bearer"})
        if not self.limiter.allow(client_ip):
            raise HttpError(429, "rate_limited")
        data = await self._read_json_body(reader, headers)

        title = data.get("title", "消息提醒")
        if not isinstance(title, str) or len(title) > 200:
            raise HttpError(400, "invalid_title")
        if "body" not in data or not isinstance(data["body"], str) or len(data["body"]) > 8000:
            raise HttpError(400, "invalid_body")
        body = data["body"]
        channel = data.get("channel", "default")
        if not valid_channel(channel, allow_wildcard=False):
            raise HttpError(400, "invalid_channel")
        ttl = data.get("ttl", 604800)
        if isinstance(ttl, bool) or not isinstance(ttl, int) or not (60 <= ttl <= 2592000):
            raise HttpError(400, "invalid_ttl")
        priority = data.get("priority", "high")
        if priority not in ("high", "normal"):
            raise HttpError(400, "invalid_priority")

        try:
            message, delivered = self._publish_message_sync(channel, title, body, ttl, priority)
        except sqlite3.Error as e:
            logger.error("db insert failed err=%s", type(e).__name__)
            raise HttpError(500, "database_error")

        online = len(self.connections)
        logger.info("send ok ip=%s seq=%d channel=%s delivered=%d online=%d", client_ip, message["seq"], channel, delivered, online)
        await self._write_http(writer, http_response(200, {
            "ok": True, "seq": message["seq"], "id": message["id"], "online": online, "delivered": delivered
        }))

    async def _handle_tasks_list(self, reader, writer, headers, query, client_ip):
        self._check_task_auth_and_rate(headers, client_ip)
        status = query.get("status", ["all"])[-1]
        if status not in ("pending", "all"):
            raise HttpError(400, "invalid_status")
        limit_raw = query.get("limit", ["500"])[-1].strip()
        if not limit_raw.isdigit() or int(limit_raw) < 1:
            raise HttpError(400, "invalid_limit")
        limit = min(int(limit_raw), 500)

        if status == "pending":
            rows = self.db.execute(
                "SELECT " + ", ".join(TASK_FIELDS) + " FROM scheduled_tasks "
                "WHERE status = 'pending' ORDER BY run_at ASC, created_at ASC LIMIT ?",
                (limit,),
            ).fetchall()
        else:
            rows = self.db.execute(
                "SELECT " + ", ".join(TASK_FIELDS) + " FROM scheduled_tasks "
                "ORDER BY CASE WHEN status = 'pending' THEN 0 ELSE 1 END ASC, "
                "CASE WHEN status = 'pending' THEN run_at ELSE NULL END ASC, "
                "CASE WHEN status = 'pending' THEN NULL ELSE COALESCE(sent_at, cancelled_at, created_at) END DESC, "
                "created_at DESC LIMIT ?",
                (limit,),
            ).fetchall()
        await self._write_http(writer, http_response(200, {
            "ok": True, "server_time": now_ms(), "tasks": [self._row_to_task(r) for r in rows]
        }))

    async def _handle_task_create(self, reader, writer, headers, client_ip):
        self._check_task_auth_and_rate(headers, client_ip)
        data = await self._read_json_body(reader, headers)

        title = data.get("title", TASK_DEFAULT_TITLE)
        if not isinstance(title, str):
            raise HttpError(400, "invalid_title")
        title = title.strip()
        if not title or len(title) > 200:
            raise HttpError(400, "invalid_title")
        if "body" not in data or not isinstance(data["body"], str) or len(data["body"]) > 8000:
            raise HttpError(400, "invalid_body")
        body = data["body"]
        now = now_ms()
        run_at = data.get("run_at")
        if isinstance(run_at, bool) or not isinstance(run_at, int):
            raise HttpError(400, "invalid_run_at")
        if run_at < now - TASK_RUN_AT_PAST_MS or run_at > now + TASK_RUN_AT_FUTURE_MS:
            raise HttpError(400, "invalid_run_at")
        channel = data.get("channel", "default")
        if not valid_channel(channel, allow_wildcard=False):
            raise HttpError(400, "invalid_channel")
        priority = data.get("priority", "high")
        if not isinstance(priority, str) or priority not in ("high", "normal"):
            raise HttpError(400, "invalid_priority")
        ttl = data.get("ttl", TASK_DEFAULT_TTL)
        if isinstance(ttl, bool) or not isinstance(ttl, int) or not (60 <= ttl <= 2592000):
            raise HttpError(400, "invalid_ttl")

        task_id = str(uuid.uuid4())
        try:
            if self.db.in_transaction:
                self.db.rollback()
            self.db.execute("BEGIN IMMEDIATE")
            cnt_row = self.db.execute(
                "SELECT COUNT(*) FROM scheduled_tasks WHERE status = 'pending'"
            ).fetchone()
            if cnt_row and int(cnt_row[0]) >= MAX_PENDING_TASKS:
                self.db.rollback()
                raise HttpError(429, "too_many_pending_tasks")
            self.db.execute(
                "INSERT INTO scheduled_tasks "
                "(id, title, body, channel, priority, ttl, run_at, created_at, status, sent_at, cancelled_at, message_seq) "
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'pending', NULL, NULL, NULL)",
                (task_id, title, body, channel, priority, ttl, run_at, now),
            )
            self.db.commit()
        except HttpError:
            raise
        except sqlite3.Error as e:
            if self.db.in_transaction:
                self.db.rollback()
            logger.error("task insert failed err=%s", type(e).__name__)
            raise HttpError(500, "database_error")

        task = self._get_task_dict(task_id)
        self._wake_task_scheduler()
        self._fanout_tasks_changed(channel)
        logger.info("task created id=%s channel=%s run_at=%d status=pending", task_id, channel, run_at)
        await self._write_http(writer, http_response(200, {"ok": True, "task": task}))

    @staticmethod
    def _extract_task_id(data):
        task_id = data.get("id")
        if not isinstance(task_id, str) or not task_id.strip() or len(task_id) > 64:
            raise HttpError(400, "invalid_id")
        return task_id.strip()

    async def _handle_task_cancel(self, reader, writer, headers, client_ip):
        self._check_task_auth_and_rate(headers, client_ip)
        data = await self._read_json_body(reader, headers)
        task_id = self._extract_task_id(data)
        row = self._get_task_row(task_id)
        if row is None:
            raise HttpError(404, "task_not_found")
        current = self._row_to_task(row)
        if current["status"] == "sent":
            raise HttpError(409, "task_already_sent")
        if current["status"] == "cancelled":
            await self._write_http(writer, http_response(200, {"ok": True, "task": current}))
            return

        now = now_ms()
        try:
            cur = self.db.execute(
                "UPDATE scheduled_tasks SET status = 'cancelled', cancelled_at = ? WHERE id = ? AND status = 'pending'",
                (now, task_id),
            )
            self.db.commit()
            changed = cur.rowcount == 1
        except sqlite3.Error as e:
            self.db.rollback()
            logger.error("task cancel failed id=%s err=%s", task_id, type(e).__name__)
            raise HttpError(500, "database_error")

        task = self._get_task_dict(task_id)
        if changed:
            self._wake_task_scheduler()
            self._fanout_tasks_changed(current["channel"])
            logger.info("task cancelled id=%s channel=%s status=cancelled", task_id, current["channel"])
        await self._write_http(writer, http_response(200, {"ok": True, "task": task}))

    async def _handle_task_delete(self, reader, writer, headers, client_ip):
        self._check_task_auth_and_rate(headers, client_ip)
        data = await self._read_json_body(reader, headers)
        task_id = self._extract_task_id(data)
        row = self._get_task_row(task_id)
        if row is None:
            raise HttpError(404, "task_not_found")
        channel = row[3]
        try:
            cur = self.db.execute("DELETE FROM scheduled_tasks WHERE id = ?", (task_id,))
            self.db.commit()
            deleted = cur.rowcount == 1
        except sqlite3.Error as e:
            self.db.rollback()
            logger.error("task delete failed id=%s err=%s", task_id, type(e).__name__)
            raise HttpError(500, "database_error")
        if not deleted:
            raise HttpError(404, "task_not_found")
        self._wake_task_scheduler()
        self._fanout_tasks_changed(channel)
        logger.info("task deleted id=%s channel=%s", task_id, channel)
        await self._write_http(writer, http_response(200, {"ok": True, "deleted": True}))

    @staticmethod
    def scheduled_message_id(task_id):
        return str(uuid.uuid5(SCHEDULED_MSG_NAMESPACE, SCHEDULED_MSG_PREFIX + task_id))

    def _fire_task_sync(self, task_id):
        # Single event-loop thread, NO await inside this transaction.
        # Returns (fired_now, message_or_None, channel_or_None).
        try:
            if self.db.in_transaction:
                self.db.rollback()
            self.db.execute("BEGIN IMMEDIATE")
            row = self.db.execute(
                "SELECT " + ", ".join(TASK_FIELDS) + " FROM scheduled_tasks WHERE id = ?",
                (task_id,),
            ).fetchone()
            task = self._row_to_task(row)
            if task is None or task["status"] != "pending":
                self.db.rollback()
                return False, None, None

            now = now_ms()
            msg_id = self.scheduled_message_id(task_id)
            existing = self.db.execute(
                "SELECT seq, ts FROM messages WHERE id = ?", (msg_id,)
            ).fetchone()
            if existing is not None:
                seq = int(existing[0])
                cur = self.db.execute(
                    "UPDATE scheduled_tasks SET status = 'sent', sent_at = ?, message_seq = ? "
                    "WHERE id = ? AND status = 'pending'",
                    (now, seq, task_id),
                )
                if cur.rowcount != 1:
                    self.db.rollback()
                    return False, None, None
                self.db.commit()
                logger.info("task recovered sent id=%s seq=%d channel=%s status=sent", task_id, seq, task["channel"])
                return False, None, task["channel"]

            message = self._insert_message_sync(
                task["channel"], task["title"], task["body"], task["ttl"], task["priority"],
                msg_id=msg_id, ts=now, commit=False,
            )
            cur = self.db.execute(
                "UPDATE scheduled_tasks SET status = 'sent', sent_at = ?, message_seq = ? "
                "WHERE id = ? AND status = 'pending'",
                (now, message["seq"], task_id),
            )
            if cur.rowcount != 1:
                self.db.rollback()
                logger.warning("task claim race lost id=%s", task_id)
                return False, None, None
            self.db.commit()
            return True, message, task["channel"]
        except Exception as e:
            if self.db.in_transaction:
                self.db.rollback()
            logger.error("task fire failed id=%s err=%s", task_id, type(e).__name__)
            return False, None, None

    def _trigger_due_tasks(self):
        now = now_ms()
        rows = self.db.execute(
            "SELECT id, channel FROM scheduled_tasks WHERE status = 'pending' AND run_at <= ? "
            "ORDER BY run_at ASC, created_at ASC LIMIT ?",
            (now, TASK_SCHEDULER_BATCH),
        ).fetchall()
        fired = 0
        for task_id, channel in rows:
            fired_now, message, ch = self._fire_task_sync(task_id)
            if fired_now and message is not None:
                delivered = self._fanout_message(message)
                self._fanout_tasks_changed(message["channel"])
                fired += 1
                logger.info(
                    "task sent id=%s seq=%d channel=%s delivered=%d status=sent",
                    task_id, message["seq"], message["channel"], delivered,
                )
            elif ch is not None:
                # Recovered pre-existing message: do not re-fanout the message itself.
                self._fanout_tasks_changed(ch)
        return fired

    async def scheduler_loop(self):
        if self.task_event is None:
            self.task_event = asyncio.Event()
        while not self.stopping:
            timeout = 1.0
            try:
                self._trigger_due_tasks()
                # No await between Event.clear(), MIN(run_at) query and timeout calculation.
                self.task_event.clear()
                row = self.db.execute(
                    "SELECT MIN(run_at) FROM scheduled_tasks WHERE status = 'pending'"
                ).fetchone()
                next_run_at = row[0] if row and row[0] is not None else None
                if next_run_at is not None:
                    timeout = min(60.0, max(0.05, (int(next_run_at) - now_ms()) / 1000.0))
                else:
                    timeout = 3600.0
            except asyncio.CancelledError:
                raise
            except Exception as e:
                logger.error("scheduler loop failed err=%s", type(e).__name__)
                timeout = 1.0
            try:
                await asyncio.wait_for(self.task_event.wait(), timeout=timeout)
            except asyncio.TimeoutError:
                pass
            except asyncio.CancelledError:
                raise

    async def _handle_ws(self, reader, writer, headers, query, raw_path, client_ip):
        header_auth = self._bearer_ok(headers.get("authorization"))
        query_auth = any(token_equal(t, self.token) for t in query.get("token", []))
        if not (header_auth or query_auth):
            logger.warning("ws auth rejected ip=%s", client_ip)
            await self._write_http(writer, http_response(401, {"ok": False, "error": "unauthorized"}, {"WWW-Authenticate": "Bearer"}))
            return
        upgrade = headers.get("upgrade", "")
        conn_tokens = [x.strip().lower() for x in headers.get("connection", "").split(",")]
        if "websocket" not in [x.strip().lower() for x in upgrade.split(",")] or "upgrade" not in conn_tokens:
            raise HttpError(400, "bad_websocket_upgrade")
        if headers.get("sec-websocket-version", "").strip() != "13":
            raise HttpError(400, "unsupported_websocket_version", {"Sec-WebSocket-Version": "13"})
        key = headers.get("sec-websocket-key", "").strip()
        try:
            decoded = base64.b64decode(key.encode("ascii"), validate=True)
        except Exception:
            raise HttpError(400, "invalid_websocket_key")
        if len(decoded) != 16:
            raise HttpError(400, "invalid_websocket_key")
        accept = base64.b64encode(hashlib.sha1((key + WS_GUID).encode("ascii")).digest()).decode("ascii")
        response = (
            "HTTP/1.1 101 Switching Protocols\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            "Sec-WebSocket-Accept: " + accept + "\r\n\r\n"
        ).encode("latin-1")
        writer.write(response)
        await writer.drain()
        query_channel = query.get("channel", ["default"])[0] or "default"
        conn = WSConnection(self, reader, writer, client_ip, query_channel)
        await conn.run()


class WSConnection:
    def __init__(self, server, reader, writer, client_ip, query_channel):
        self.server = server
        self.reader = reader
        self.writer = writer
        self.client_ip = client_ip
        self.query_channel = query_channel
        self.conn_id = server.next_conn_id()
        self.device = ""
        self.channel = query_channel if valid_channel(query_channel, True) else "default"
        self.last_seq = 0
        self.queue = None
        self.writer_task = None
        self.watchdog_task = None
        self._write_lock = asyncio.Lock()
        self.closing = False
        self.close_sent = False
        self.last_rx = time.monotonic()
        self.idle_ping_sent = False
        self.frag_buf = None
        self.ack_count = 0
        self.last_ack_seq = 0

    async def run(self):
        try:
            deadline = time.monotonic() + HELLO_TIMEOUT
            while True:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise asyncio.TimeoutError()
                text = await asyncio.wait_for(self._receive_text(), timeout=remaining)
                try:
                    hello = json.loads(text, parse_constant=reject_constant)
                except (ValueError, TypeError):
                    raise FrameError(1008, b"invalid hello json")
                if not isinstance(hello, dict) or hello.get("type") != "hello":
                    raise FrameError(1008, b"expected hello")
                break

            device = hello.get("device", "")
            if device is None:
                device = ""
            if not isinstance(device, str) or len(device) > 128:
                raise FrameError(1008, b"invalid device")
            channel = hello.get("channel", self.query_channel)
            if channel is None:
                channel = self.query_channel
            if not valid_channel(channel, allow_wildcard=True):
                raise FrameError(1008, b"invalid channel")
            last_seq = hello.get("last_seq", 0)
            if isinstance(last_seq, bool) or not isinstance(last_seq, int) or last_seq < 0:
                raise FrameError(1008, b"invalid last_seq")

            self.device = device
            self.channel = channel
            self.last_seq = last_seq

            # Critical atomic section: NO await between queue creation, hello_ok,
            # backlog enqueue and online registration.
            self.queue = asyncio.Queue(maxsize=0)
            self.writer_task = asyncio.create_task(self._writer_loop())
            max_seq, _ = self.server.get_max_seq_and_count()
            self.queue.put_nowait(json_text({
                "type": "hello_ok",
                "server_time": now_ms(),
                "max_seq": max_seq,
                "channel": self.channel,
            }))
            now = now_ms()
            cur = self.server.db.execute(
                "SELECT seq, id, channel, title, body, ts, priority FROM messages "
                "WHERE seq > ? AND (channel = ? OR channel = '*') AND expires_at > ? ORDER BY seq ASC",
                (self.last_seq, self.channel, now),
            )
            backlog = 0
            overflow = False
            while True:
                batch = cur.fetchmany(100)
                if not batch:
                    break
                for row in batch:
                    backlog += 1
                    if backlog > MAX_BACKLOG:
                        overflow = True
                        break
                    self.queue.put_nowait(json_text({
                        "type": "message",
                        "seq": int(row[0]),
                        "id": row[1],
                        "channel": row[2],
                        "title": row[3],
                        "body": row[4],
                        "ts": int(row[5]),
                        "priority": row[6],
                    }))
                if overflow:
                    break
            cur.close()
            if overflow:
                logger.warning("ws backlog overflow conn=%d limit=%d", self.conn_id, MAX_BACKLOG)
                await self.shutdown(1009, b"backlog limit exceeded")
                return
            self.server.connections[self.conn_id] = self
            self.watchdog_task = asyncio.create_task(self._watchdog_loop())
            logger.info(
                "ws online conn=%d channel=%s backlog=%d last_seq=%d online=%d ip=%s",
                self.conn_id, self.channel, backlog, self.last_seq, len(self.server.connections), self.client_ip,
            )

            while not self.closing:
                text = await self._receive_text()
                await self._handle_app_text(text)
        except asyncio.TimeoutError:
            await self.shutdown(1008, b"hello timeout")
        except PeerClosed as pc:
            await self.shutdown(echo_close=pc.payload)
        except FrameError as fe:
            await self.shutdown(fe.code, fe.reason)
        except (asyncio.IncompleteReadError, ConnectionError, BrokenPipeError):
            pass
        except asyncio.CancelledError:
            raise
        except Exception as e:
            logger.warning("ws connection error conn=%d err=%s", self.conn_id, type(e).__name__)
            await self.shutdown(1011, b"internal error")
        finally:
            self.closing = True
            self.server.connections.pop(self.conn_id, None)
            current = asyncio.current_task()
            tasks = [t for t in (self.writer_task, self.watchdog_task) if t is not None and t is not current]
            for t in tasks:
                if not t.done():
                    t.cancel()
            if tasks:
                await asyncio.gather(*tasks, return_exceptions=True)
            self.writer.close()
            try:
                await asyncio.wait_for(self.writer.wait_closed(), timeout=3.0)
            except Exception:
                pass

    async def _receive_text(self):
        while True:
            fin, opcode, payload = await read_client_frame(self.reader)
            self.last_rx = time.monotonic()
            self.idle_ping_sent = False
            if opcode == 0x8:
                if len(payload) == 1:
                    raise FrameError(1002, b"invalid close length")
                if len(payload) >= 2:
                    code = struct.unpack("!H", payload[:2])[0]
                    if not valid_close_code(code):
                        raise FrameError(1002, b"invalid close code")
                    try:
                        payload[2:].decode("utf-8")
                    except UnicodeDecodeError:
                        raise FrameError(1007, b"invalid close reason")
                raise PeerClosed(payload)
            if opcode == 0x9:
                await self.send_ws_frame(0xA, payload)
                continue
            if opcode == 0xA:
                continue
            if opcode == 0x2:
                raise FrameError(1003, b"binary unsupported")
            if opcode == 0x1:
                if self.frag_buf is not None:
                    raise FrameError(1002, b"unexpected new data frame")
                if fin:
                    try:
                        return payload.decode("utf-8")
                    except UnicodeDecodeError:
                        raise FrameError(1007, b"invalid utf-8")
                self.frag_buf = bytearray(payload)
                continue
            if opcode == 0x0:
                if self.frag_buf is None:
                    raise FrameError(1002, b"unexpected continuation")
                if len(self.frag_buf) + len(payload) > MAX_WS_MESSAGE:
                    raise FrameError(1009, b"message too large")
                self.frag_buf.extend(payload)
                if fin:
                    whole = bytes(self.frag_buf)
                    self.frag_buf = None
                    try:
                        return whole.decode("utf-8")
                    except UnicodeDecodeError:
                        raise FrameError(1007, b"invalid utf-8")
                continue

    async def _handle_app_text(self, text):
        try:
            msg = json.loads(text, parse_constant=reject_constant)
        except (ValueError, TypeError):
            raise FrameError(1007, b"invalid json")
        if not isinstance(msg, dict):
            raise FrameError(1008, b"json object required")
        mtype = msg.get("type")
        if mtype == "ping":
            await self.send_json({"type": "pong", "t": msg.get("t")})
        elif mtype == "ack":
            seq = msg.get("seq")
            if isinstance(seq, int) and not isinstance(seq, bool) and seq >= 0:
                self.ack_count += 1
                self.last_ack_seq = max(self.last_ack_seq, seq)
                self.server.total_acks += 1

    async def send_ws_frame(self, opcode, payload):
        if self.closing and opcode != 0x8:
            return
        frame = encode_frame(opcode, payload)
        async with self._write_lock:
            self.writer.write(frame)
            await self.writer.drain()

    async def send_json(self, obj):
        await self.send_ws_frame(0x1, json_bytes(obj))

    async def _writer_loop(self):
        try:
            while not self.closing:
                item = await self.queue.get()
                if item is None or self.closing:
                    break
                await self.send_ws_frame(0x1, item.encode("utf-8"))
        except asyncio.CancelledError:
            raise
        except Exception as e:
            logger.info("ws writer stopped conn=%d err=%s", self.conn_id, type(e).__name__)
            await self.shutdown(1001, b"writer stopped")

    async def _watchdog_loop(self):
        try:
            while not self.closing:
                await asyncio.sleep(10.0)
                if self.closing:
                    break
                if self.queue is not None and self.queue.qsize() > MAX_QUEUE:
                    logger.warning("ws slow consumer conn=%d qsize=%d", self.conn_id, self.queue.qsize())
                    await self.shutdown(1013, b"slow consumer")
                    return
                idle = time.monotonic() - self.last_rx
                if idle > IDLE_CLOSE_AFTER:
                    logger.info("ws idle close conn=%d idle=%.0f", self.conn_id, idle)
                    await self.shutdown(1001, b"idle timeout")
                    return
                if idle > IDLE_PING_AFTER and not self.idle_ping_sent:
                    self.idle_ping_sent = True
                    await self.send_ws_frame(0x9, b"push-relay-ping")
        except asyncio.CancelledError:
            raise
        except Exception as e:
            logger.info("ws watchdog stopped conn=%d err=%s", self.conn_id, type(e).__name__)

    async def shutdown(self, code=None, reason=b"", echo_close=None):
        if self.closing:
            return
        self.closing = True
        self.server.connections.pop(self.conn_id, None)
        current = asyncio.current_task()
        wt = self.writer_task
        if wt is not None and wt is not current and not wt.done():
            wt.cancel()
            try:
                await wt
            except asyncio.CancelledError:
                pass
            except Exception:
                pass
        payload = None
        if echo_close is not None:
            payload = echo_close
        elif code is not None and not self.close_sent:
            payload = struct.pack("!H", code) + reason[:123]
        try:
            if payload is not None and not self.close_sent:
                self.close_sent = True
                async with self._write_lock:
                    self.writer.write(encode_frame(0x8, payload))
                    await asyncio.wait_for(self.writer.drain(), timeout=2.0)
        except Exception:
            pass
        self.writer.close()


def load_config(path):
    with open(path, "r", encoding="utf-8") as f:
        cfg = json.load(f)
    if not isinstance(cfg, dict) or not isinstance(cfg.get("token"), str) or len(cfg["token"]) < 32:
        raise SystemExit("config.json must contain a strong 'token' (>=32 chars)")
    return cfg


async def run_server(args):
    cfg = load_config(args.config)
    token = cfg["token"]
    host = args.host or cfg.get("host", "127.0.0.1")
    port = args.port if args.port is not None else int(cfg.get("port", 18765))
    db_path = args.db or cfg.get("db", "/var/lib/push-relay/messages.db")
    if host != "127.0.0.1":
        raise SystemExit("push-relay must listen on 127.0.0.1")

    server = PushServer(token, db_path)
    server.task_event = asyncio.Event()
    stop_event = asyncio.Event()
    loop = asyncio.get_running_loop()

    def request_stop():
        if not stop_event.is_set():
            stop_event.set()

    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            loop.add_signal_handler(sig, request_stop)
        except (NotImplementedError, RuntimeError):
            signal.signal(sig, lambda s, frame: loop.call_soon_threadsafe(request_stop))

    srv = await asyncio.start_server(server.handle_client, host, port, limit=MAX_HTTP_HEAD)
    logger.info("push-relay listening on %s:%d version=1", host, port)
    cleanup_task = asyncio.create_task(server.cleanup_loop(stop_event))
    scheduler_task = asyncio.create_task(server.scheduler_loop())
    try:
        await stop_event.wait()
    finally:
        logger.info("push-relay shutting down online=%d", len(server.connections))
        srv.close()
        await srv.wait_closed()
        server.stopping = True
        scheduler_task.cancel()
        cleanup_task.cancel()
        await asyncio.gather(scheduler_task, cleanup_task, return_exceptions=True)
        await asyncio.gather(
            *(c.shutdown(1001, b"server shutdown") for c in list(server.connections.values())),
            return_exceptions=True,
        )
        server.db.close()


def main():
    parser = argparse.ArgumentParser(description="push-relay stdlib HTTP/WebSocket relay")
    parser.add_argument("--config", default=os.environ.get("PUSH_RELAY_CONFIG", "/etc/push-relay/config.json"))
    parser.add_argument("--host", default=None)
    parser.add_argument("--port", type=int, default=None)
    parser.add_argument("--db", default=None)
    parser.add_argument("--log-level", default="INFO")
    args = parser.parse_args()
    logging.basicConfig(
        level=getattr(logging, args.log_level.upper(), logging.INFO),
        stream=sys.stdout,
        format="%(asctime)s %(levelname)s %(name)s %(message)s",
    )
    try:
        asyncio.run(run_server(args))
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
