#!/usr/bin/env python3
"""Quick test sender. Usage:
  python push-server/send-test.py "标题" "正文" [--channel default] [--ttl 604800]
"""
import argparse
import json
import pathlib
import urllib.request

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("title")
    ap.add_argument("body")
    ap.add_argument("--channel", default="default")
    ap.add_argument("--ttl", type=int, default=604800)
    ap.add_argument("--config", default=str(pathlib.Path(__file__).resolve().parent.parent / ".secrets" / "push-server.json"))
    args = ap.parse_args()
    cfg = json.loads(pathlib.Path(args.config).read_text(encoding="utf-8"))
    payload = json.dumps({"title": args.title, "body": args.body, "channel": args.channel, "ttl": args.ttl}, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(cfg["api_url"], data=payload, method="POST", headers={
        "Authorization": "Bearer " + cfg["token"],
        "Content-Type": "application/json; charset=utf-8",
    })
    with urllib.request.urlopen(req, timeout=15) as resp:
        print(resp.status, resp.read().decode("utf-8"))

if __name__ == "__main__":
    main()
