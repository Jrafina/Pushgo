import os, socket, struct, subprocess, threading, hashlib, base64, time, pathlib, sys

root = pathlib.Path.cwd()
java_src_dir = root / "PushAssistant" / "app" / "src" / "main" / "java" / "com" / "jrafina" / "pushassistant" / "net"
out_dir = pathlib.Path(os.environ["TEMP"]) / "ws-protocol-unit-classes"
import shutil
if out_dir.exists(): shutil.rmtree(out_dir)
out_dir.mkdir(parents=True)
subprocess.run(["javac", "--release", "8", "-encoding", "UTF-8", "-d", str(out_dir), str(java_src_dir / "WsClient.java"), str(root / "PushAssistant" / "tools" / "WsProtocolUnitTest.java")], check=True)

def recv_exact(conn, n):
    b = b""
    while len(b) < n:
        c = conn.recv(n - len(b))
        if not c: raise EOFError("socket closed")
        b += c
    return b

def read_frame(conn):
    b0, b1 = recv_exact(conn, 2)
    opcode = b0 & 0xf
    masked = bool(b1 & 0x80)
    ln = b1 & 0x7f
    if ln == 126: ln = struct.unpack("!H", recv_exact(conn, 2))[0]
    elif ln == 127: ln = struct.unpack("!Q", recv_exact(conn, 8))[0]
    mask = recv_exact(conn, 4) if masked else None
    data = bytearray(recv_exact(conn, ln))
    if mask:
        for i in range(len(data)): data[i] ^= mask[i % 4]
    return opcode, bytes(data), masked

def frame(op, payload, fin=True, mask_server=False):
    b0 = (0x80 if fin else 0) | op
    n = len(payload)
    head = bytes([b0]) + (bytes([n]) if n < 126 else b"\x7e" + struct.pack("!H", n))
    return head + payload

srv = socket.socket()
srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
srv.bind(("127.0.0.1", 0))
srv.listen(5)
port = srv.getsockname()[1]
result = {}

def server_worker():
    conn, _ = srv.accept()
    conn.settimeout(10)
    req = b""
    while b"\r\n\r\n" not in req:
        req += conn.recv(4096)
    headers = {}
    lines = req.decode("latin1").split("\r\n")
    for line in lines[1:]:
        if ":" in line:
            k, v = line.split(":", 1)
            headers[k.strip().lower()] = v.strip()
    accept = base64.b64encode(hashlib.sha1((headers["sec-websocket-key"] + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()).decode()
    resp = ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n").encode("latin1")

    full = '{"type":"message","body":"分片测试✅"}'.encode("utf-8")
    idx = full.index("✅".encode("utf-8")) + 1  # split right inside multi-byte UTF-8 codepoint
    part1, part2 = full[:idx], full[idx:]
    # Coalesce HTTP 101 + first fragment in one write to catch BufferedReader over-read bugs.
    conn.sendall(resp + frame(0x1, part1, fin=False))
    time.sleep(0.05)
    conn.sendall(frame(0x0, part2, fin=True))
    conn.sendall(frame(0x9, b"server-ping"))

    expected_len = len(("你好-大文本-" + "x" * 70000).encode("utf-8"))
    got_big = got_pong = got_client_ping = False
    deadline = time.time() + 10
    while time.time() < deadline and not (got_big and got_pong and got_client_ping):
        op, data, masked = read_frame(conn)
        if op == 0x1:
            assert masked and len(data) == expected_len, (op, masked, len(data))
            got_big = True
        elif op == 0xA:
            assert data == b"server-ping"
            got_pong = True
        elif op == 0x9:
            assert masked and data == b"client-ping-payload"
            got_client_ping = True
            conn.sendall(frame(0xA, data))
    assert got_big and got_pong and got_client_ping, (got_big, got_pong, got_client_ping)
    conn.sendall(frame(0x8, struct.pack("!H", 1000) + b"done"))
    op, data, masked = read_frame(conn)
    assert op == 0x8, op
    result["closed_echo"] = True
    conn.close()
    srv.close()

t = threading.Thread(target=server_worker, daemon=True)
t.start()
proc = subprocess.run(["java", "-cp", str(out_dir), "WsProtocolUnitTest", str(port)], capture_output=True, text=True, timeout=30)
t.join(timeout=5)
print(proc.stdout.strip())
if proc.stderr.strip(): print(proc.stderr.strip(), file=sys.stderr)
assert proc.returncode == 0, proc.returncode
assert result.get("closed_echo"), "server did not see close echo"
print("PYTHON_WS_MOCK_VERIFICATION PASS")
