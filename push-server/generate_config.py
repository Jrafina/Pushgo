#!/usr/bin/env python3
"""Generate/reuse local push-relay token and write .secrets/push-server.json (never prints token)."""

import argparse
import json
import os
import secrets
from pathlib import Path


def default_domain(host):
    return host.replace(".", "-") + ".sslip.io"


def main():
    root = Path(__file__).resolve().parent.parent
    parser = argparse.ArgumentParser(description="Generate local push-relay client/server connection config")
    parser.add_argument("--host", default="38.76.172.228")
    parser.add_argument("--ssh-port", type=int, default=22)
    parser.add_argument("--domain", default=None)
    parser.add_argument("--output", default=str(root / ".secrets" / "push-server.json"))
    parser.add_argument("--new-token", action="store_true")
    args = parser.parse_args()

    domain = args.domain or default_domain(args.host)
    out = Path(args.output).resolve()
    token = None
    if out.exists() and not args.new_token:
        try:
            old = json.loads(out.read_text(encoding="utf-8"))
            candidate = old.get("token") if isinstance(old, dict) else None
            if isinstance(candidate, str) and len(candidate) >= 32:
                token = candidate
        except (OSError, ValueError):
            pass
    if token is None:
        token = secrets.token_hex(24)

    data = {
        "token": token,
        "port": 18765,
        "wss_url": "wss://%s/push/ws" % domain,
        "api_url": "https://%s/push/api/send" % domain,
        "status_url": "https://%s/push/api/status" % domain,
        "ssh_port": args.ssh_port,
        "host": args.host,
    }
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    try:
        os.chmod(out, 0o600)
    except OSError:
        pass
    print(str(out))


if __name__ == "__main__":
    main()
