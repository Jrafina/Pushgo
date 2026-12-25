import json, time, threading, subprocess, socket, http.server, datetime, pathlib, sys

port = int(sys.argv[1])
key = "mock-ai-secret-key"
fence = chr(96) * 3

class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def _send(self, code, obj):
        b = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def _auth_ok(self):
        return self.headers.get("Authorization") == ("Bearer " + key)

    def do_GET(self):
        if self.path == "/models":
            self._send(404, {"error": "not found, use /v1"})
            return
        if self.path != "/v1/models":
            self._send(404, {"error": "not found"})
            return
        if not self._auth_ok():
            self._send(401, {"error": "invalid key: " + self.headers.get("Authorization", "")})
            return
        self._send(200, {"object": "list", "data": [{"id": "demo-chat", "object": "model"}, {"id": "demo-fast", "object": "model"}]})

    def do_POST(self):
        if self.path == "/chat/completions":
            self._send(404, {"error": "not found"})
            return
        if self.path != "/v1/chat/completions":
            self._send(404, {"error": "not found"})
            return
        if not self._auth_ok():
            self._send(401, {"error": "unauthorized"})
            return
        n = int(self.headers.get("Content-Length", "0"))
        req = json.loads(self.rfile.read(n).decode("utf-8"))
        assert req.get("model") in ("demo-chat", "demo-fast"), req.get("model")
        assert req.get("stream") is False
        msgs = req["messages"]
        sys_prompt = msgs[0]["content"]
        assert "当前用户本地时间" in sys_prompt and "yyyy-MM-dd HH:mm:ss" in sys_prompt
        sentence = msgs[-1]["content"]
        now = datetime.datetime.now().astimezone()
        if "错误过去" in sentence:
            dt_str = "2020-01-01 08:00:00"
            title, body = "过期", "测试过去"
        elif "十秒" in sentence or "10秒" in sentence:
            dt_str = (now + datetime.timedelta(seconds=10)).strftime("%Y-%m-%d %H:%M:%S")
            title, body = "喝水提醒", "记得喝水"
        else:
            dt_str = (now + datetime.timedelta(seconds=65)).strftime("%Y-%m-%d %H:%M:%S")
            title, body = "喝水提醒", "记得喝水"
        inner = json.dumps({"title": title, "body": body, "local_datetime": dt_str}, ensure_ascii=False)
        content = fence + "json\n" + inner + "\n" + fence
        self._send(200, {"id": "chatcmpl-test", "object": "chat.completion", "created": int(time.time()), "model": req["model"],
                         "choices": [{"index": 0, "message": {"role": "assistant", "content": content}, "finish_reason": "stop"}]})

srv = http.server.ThreadingHTTPServer(("127.0.0.1", port), Handler)
t = threading.Thread(target=srv.serve_forever, daemon=True)
t.start()
root = pathlib.Path(__file__).resolve().parent.parent.parent
out = pathlib.Path.home().joinpath("AppData", "Local", "Temp", "ai-client-test-classes")
import shutil
if out.exists(): shutil.rmtree(out)
out.mkdir(parents=True)
base = root / "PushAssistant" / "app" / "src" / "main" / "java" / "com" / "jrafina" / "pushassistant"
sources = [base / "net" / "JsonMini.java", base / "net" / "AiClient.java", base / "net" / "WsClient.java", base / "HttpJson.java", root / "PushAssistant" / "tools" / "AiClientLiveTest.java"]
subprocess.run(["javac", "--release", "8", "-encoding", "UTF-8", "-d", str(out)] + [str(p) for p in sources], check=True)
try:
    cmd = ["java", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-cp", str(out), "com.jrafina.pushassistant.AiClientLiveTest", f"http://127.0.0.1:{port}", str(root / ".secrets" / "push-server.json")]
    p = subprocess.run(cmd, timeout=90)
    sys.exit(p.returncode)
finally:
    srv.shutdown()
    srv.server_close()
