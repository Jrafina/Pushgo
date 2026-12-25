[CmdletBinding()]
param(
    [string]$ServerHost = "38.76.172.228",
    [int]$SshPort = 22,
    [string]$SshUser = "root",
    [string]$KeyPath = "$HOME\.ssh\id_ed25519",
    [string]$Domain = "38-76-172-228.sslip.io",
    [switch]$SkipLocalTests,
    [switch]$SkipRemoteE2E
)

$ErrorActionPreference = "Stop"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$env:PYTHONIOENCODING = "utf-8"

$ProjectRoot = Split-Path -Parent $PSScriptRoot
$SecretDir = Join-Path $ProjectRoot ".secrets"
$SecretFile = Join-Path $SecretDir "push-server.json"
$BaselineFile = Join-Path $PSScriptRoot "predeploy-baseline.json"
$GenScript = Join-Path $PSScriptRoot "generate_config.py"
$TestScript = Join-Path $PSScriptRoot "test_server.py"
$ServerPy = Join-Path $PSScriptRoot "server.py"
$UnitFile = Join-Path $PSScriptRoot "push-relay.service"

foreach ($p in @($KeyPath, $GenScript, $TestScript, $ServerPy, $UnitFile)) {
    if (-not (Test-Path -LiteralPath $p)) { throw "Missing required file: $p" }
}

# 1. Generate/reuse local token config (never print the token).
& python -B $GenScript --host $ServerHost --ssh-port $SshPort --domain $Domain --output $SecretFile
if ($LASTEXITCODE -ne 0) { throw "generate_config.py failed with exit code $LASTEXITCODE" }
$secret = Get-Content -LiteralPath $SecretFile -Raw -Encoding UTF8 | ConvertFrom-Json
if (-not $secret.token -or $secret.token.Length -lt 32) { throw "Invalid token in local secrets file" }

# 2. Local automated tests must pass before touching the server.
if (-not $SkipLocalTests) {
    & python -B $TestScript
    if ($LASTEXITCODE -ne 0) { throw "Local push-relay tests failed with exit code $LASTEXITCODE" }
}

$sshBase = @('-o', 'BatchMode=yes', '-o', 'IdentitiesOnly=yes', '-i', $KeyPath)
$sshPortArgs = @('-p', "$SshPort")
$scpPortArgs = @('-P', "$SshPort")
$remoteHost = "$SshUser@$ServerHost"

function Invoke-Remote([string]$Command) {
    & ssh @sshBase @sshPortArgs $remoteHost $Command
    if ($LASTEXITCODE -ne 0) { throw "Remote command failed (exit $LASTEXITCODE): $Command" }
}

# 3. Record public baseline responses from Windows (TLS verified) before Caddy change.
$baselinePy = @'
import hashlib, json, ssl, sys, urllib.request, urllib.error
from pathlib import Path

out_file, domain = sys.argv[1], sys.argv[2]
urls = [
    "https://%s/fclip/health" % domain,
    "https://%s/" % domain,
    "https://openlist.memoxx.eu.cc/",
]
items = []
ctx = ssl.create_default_context()
for u in urls:
    try:
        with urllib.request.urlopen(u, timeout=20, context=ctx) as r:
            b = r.read()
            items.append({"url": u, "status": r.status, "length": len(b), "sha256": hashlib.sha256(b).hexdigest()})
    except urllib.error.HTTPError as e:
        b = e.read()
        items.append({"url": u, "status": e.code, "length": len(b), "sha256": hashlib.sha256(b).hexdigest()})
Path(out_file).write_text(json.dumps(items, ensure_ascii=False, indent=2), encoding="utf-8")
for it in items:
    print("BASELINE", it["url"], it["status"], it["length"], it["sha256"][:16])
'@
$baselinePy | python - $BaselineFile $Domain
if ($LASTEXITCODE -ne 0) { throw "Failed to record public HTTPS baseline" }

# 4. Prepare ASCII temporary upload artifacts inside push-server/ only.
$suffix = [guid]::NewGuid().ToString("N").Substring(0, 12)
$localSh = Join-Path $PSScriptRoot ".deploy-$suffix.sh"
$localCfg = Join-Path $PSScriptRoot ".config-$suffix.json"
$localHelper = Join-Path $PSScriptRoot ".helper-$suffix.py"

$remoteSh = "/tmp/push-relay-deploy-$suffix.sh"
$remotePy = "/tmp/push-relay-server-$suffix.py"
$remoteUnit = "/tmp/push-relay-unit-$suffix.service"
$remoteCfg = "/tmp/push-relay-config-$suffix.json"
$remoteHelper = "/tmp/push-relay-helper-$suffix.py"

# Helper Python script (runs on remote, avoids complex SSH quoting).
# Supports stats / backup_db / verify_local / cleanup modes. Never touches sqlite_sequence.
$helperPyContent = @'
import json
import os
import sqlite3
import sys
import time
import urllib.request

DB_PATH = "/var/lib/push-relay/messages.db"
TEST_CHANNELS = ("deploy_remote_e2e", "deploy_task_e2e")


def db_stats(db):
    default_count, default_max = db.execute(
        "SELECT COUNT(*), COALESCE(MAX(seq), 0) FROM messages WHERE channel = 'default'"
    ).fetchone()
    seq_row = db.execute("SELECT seq FROM sqlite_sequence WHERE name = 'messages'").fetchone()
    total_max = db.execute("SELECT COALESCE(MAX(seq), 0) FROM messages").fetchone()[0]
    return {
        "default_count": int(default_count),
        "default_max_seq": int(default_max),
        "total_max_seq": int(total_max),
        "sqlite_sequence_messages": int(seq_row[0]) if seq_row else 0,
    }


def verify_local():
    cfg = json.load(open("/etc/push-relay/config.json", encoding="utf-8"))
    deadline = time.time() + 15
    last = None
    while time.time() < deadline:
        try:
            with urllib.request.urlopen("http://127.0.0.1:18765/health", timeout=2) as r:
                h = json.loads(r.read().decode("utf-8"))
            assert set(h.keys()) == {"ok", "service", "version", "time"}, h
            assert h.get("ok") is True and h.get("service") == "push-relay" and h.get("version") == 1, h
            req = urllib.request.Request(
                "http://127.0.0.1:18765/api/status",
                headers={"Authorization": "Bearer " + cfg["token"]},
            )
            with urllib.request.urlopen(req, timeout=2) as r:
                s = json.loads(r.read().decode("utf-8"))
            assert s.get("ok") is True and isinstance(s.get("max_seq"), int), s
            print("LOCAL_VERIFY_OK", json.dumps({"health_ok": h["ok"], "status_ok": s["ok"]}), flush=True)
            return 0
        except Exception as e:
            last = e
            time.sleep(0.25)
    print("LOCAL_VERIFY_FAIL %r" % (last,), file=sys.stderr, flush=True)
    return 1


def main():
    mode = sys.argv[1]
    if mode == "stats":
        db = sqlite3.connect(DB_PATH, timeout=10.0)
        db.execute("PRAGMA busy_timeout=10000")
        out = db_stats(db)
        db.close()
        print("STATS_JSON=" + json.dumps(out), flush=True)
        return 0
    if mode == "backup_db":
        out_path = sys.argv[2]
        os.makedirs(os.path.dirname(out_path), exist_ok=True)
        src = sqlite3.connect(DB_PATH, timeout=15.0)
        src.execute("PRAGMA busy_timeout=15000")
        dst = sqlite3.connect(out_path)
        try:
            with dst:
                src.backup(dst)
            ic = dst.execute("PRAGMA integrity_check").fetchone()[0]
            assert ic == "ok", "backup integrity_check=%r" % ic
            bstats = db_stats(dst)
        finally:
            dst.close()
            src.close()
        print("DB_BACKUP_VERIFIED " + json.dumps({"file": out_path, "stats": bstats}), flush=True)
        return 0
    if mode == "verify_local":
        return verify_local()
    if mode == "cleanup":
        default_before = int(sys.argv[2])
        default_max_before = int(sys.argv[3])
        db = sqlite3.connect(DB_PATH, timeout=20.0)
        db.execute("PRAGMA busy_timeout=20000")
        try:
            db.execute("BEGIN IMMEDIATE")
            cur_t = db.execute(
                "DELETE FROM scheduled_tasks WHERE channel IN (?, ?)", TEST_CHANNELS
            )
            tasks_deleted = cur_t.rowcount
            cur_m = db.execute(
                "DELETE FROM messages WHERE channel IN (?, ?)", TEST_CHANNELS
            )
            msgs_deleted = cur_m.rowcount
            db.commit()
        except Exception:
            db.rollback()
            raise
        after = db_stats(db)
        rem_m = db.execute(
            "SELECT COUNT(*) FROM messages WHERE channel IN (?, ?)", TEST_CHANNELS
        ).fetchone()[0]
        try:
            rem_t = db.execute(
                "SELECT COUNT(*) FROM scheduled_tasks WHERE channel IN (?, ?)", TEST_CHANNELS
            ).fetchone()[0]
        except sqlite3.OperationalError:
            rem_t = 0
        db.close()
        report = {
            "messages_deleted": msgs_deleted,
            "tasks_deleted": tasks_deleted,
            "remaining_test_messages": int(rem_m),
            "remaining_test_tasks": int(rem_t),
            "default_count_before": default_before,
            "default_max_seq_before": default_max_before,
            "default_count_after": after["default_count"],
            "default_max_seq_after": after["default_max_seq"],
            "sqlite_sequence_messages_after": after["sqlite_sequence_messages"],
        }
        ok = (
            rem_m == 0 and rem_t == 0
            and after["default_count"] >= default_before
            and after["default_max_seq"] >= default_max_before
        )
        report["ok"] = ok
        print("CLEANUP_JSON=" + json.dumps(report), flush=True)
        return 0 if ok else 2
    raise SystemExit("unknown mode: " + mode)


if __name__ == "__main__":
    raise SystemExit(main())
'@

$remoteScriptContent = @'
#!/usr/bin/env bash
set -Eeuo pipefail

DOMAIN="38-76-172-228.sslip.io"
if [ $# -ge 1 ]; then DOMAIN="$1"; fi
CADDY="/etc/caddy/Caddyfile"
TS="$(date +%Y%m%d%H%M%S)"
BACKUP="$CADDY.bak.push-$TS"
if [ -e "$BACKUP" ]; then BACKUP="$BACKUP.$"; fi
SERVER_BACKUP_FILE="/opt/push-relay/server.py.bak.$TS"
DB_BACKUP_FILE="/var/lib/push-relay/backups/messages-pre-task-$TS.db"
if [ -e "$DB_BACKUP_FILE" ]; then DB_BACKUP_FILE="$DB_BACKUP_FILE.$"; fi
TMP_CADDY="$CADDY.push-tmp.$"
CADDY_CHANGED=0
SERVER_REPLACED=0

REMOTE_SH="/tmp/push-relay-deploy-__SUFFIX__.sh"
REMOTE_PY="/tmp/push-relay-server-__SUFFIX__.py"
REMOTE_UNIT="/tmp/push-relay-unit-__SUFFIX__.service"
REMOTE_CFG="/tmp/push-relay-config-__SUFFIX__.json"
REMOTE_HELPER="/tmp/push-relay-helper-__SUFFIX__.py"

rollback_caddy() {
    if [ "$CADDY_CHANGED" -eq 1 ] && [ -f "$BACKUP" ]; then
        echo "Rolling back Caddyfile from $BACKUP" >&2
        cp -a "$BACKUP" "$CADDY.restore.$$"
        mv -f "$CADDY.restore.$$" "$CADDY"
        caddy validate --config "$CADDY" --adapter caddyfile >/dev/null 2>&1 || true
        systemctl reload caddy || true
        CADDY_CHANGED=0
    fi
}

rollback_server() {
    if [ "$SERVER_REPLACED" -eq 1 ] && [ -f "$SERVER_BACKUP_FILE" ]; then
        echo "Rolling back server.py from $SERVER_BACKUP_FILE" >&2
        cp -a "$SERVER_BACKUP_FILE" "/opt/push-relay/server.py.rollback.$"
        mv -f "/opt/push-relay/server.py.rollback.$" /opt/push-relay/server.py
        systemctl restart push-relay.service || true
        python3 "$REMOTE_HELPER" verify_local || true
        SERVER_REPLACED=0
    fi
}

on_err() {
    local rc=$?
    trap - ERR
    echo "DEPLOY_ERROR rc=$rc line=$1" >&2
    rollback_caddy
    rollback_server
    exit "$rc"
}
trap 'on_err $LINENO' ERR
trap 'rm -f "$TMP_CADDY" "$CADDY.restore.$" "$REMOTE_SH" "$REMOTE_PY" "$REMOTE_UNIT" "$REMOTE_CFG" /opt/push-relay/server.py.rollback.$' EXIT

if [ "$(id -u)" != "0" ]; then
    echo "must run as root" >&2
    exit 1
fi

# Pre-validate uploaded Python syntax without writing pycache.
python3 - "$REMOTE_PY" <<'PY'
import sys
p = sys.argv[1]
with open(p, "r", encoding="utf-8") as f:
    compile(f.read(), p, "exec")
print("SERVER_SYNTAX_OK")
PY

test -f "$CADDY"
systemctl is-active --quiet caddy
caddy validate --config "$CADDY" --adapter caddyfile >/dev/null

UFW_BEFORE="$(ufw status 2>/dev/null | sha256sum || true)"
DOCKER_BEFORE="$(docker ps -q 2>/dev/null | sort | tr '\n' ' ' || true)"

# Dedicated unprivileged service account and directories.
if ! id -u pushrelay >/dev/null 2>&1; then
    useradd --system --home-dir /var/lib/push-relay --shell /usr/sbin/nologin --no-create-home pushrelay
fi
mkdir -p /opt/push-relay /etc/push-relay /var/lib/push-relay /var/lib/push-relay/backups
if [ -f /opt/push-relay/server.py ]; then
    cp -a /opt/push-relay/server.py "$SERVER_BACKUP_FILE"
fi
echo "SERVER_BACKUP_FILE=$SERVER_BACKUP_FILE"

# Consistent online SQLite backup (includes WAL) before restart.
python3 "$REMOTE_HELPER" backup_db "$DB_BACKUP_FILE"
echo "DB_BACKUP_FILE=$DB_BACKUP_FILE"

# Record default channel baseline before restart/testing.
STATS_LINE="$(python3 "$REMOTE_HELPER" stats)"
echo "$STATS_LINE"
python3 -c 'import sys, json; s=json.loads(sys.argv[1]); print("DEFAULT_COUNT_BEFORE=%d" % s["default_count"]); print("DEFAULT_MAX_SEQ_BEFORE=%d" % s["default_max_seq"])' "$(echo "$STATS_LINE" | sed 's/^STATS_JSON=//')"

install -o root -g root -m 0644 "$REMOTE_PY" /opt/push-relay/server.py
SERVER_REPLACED=1
install -o root -g root -m 0644 "$REMOTE_UNIT" /etc/systemd/system/push-relay.service
chown root:pushrelay /etc/push-relay
chmod 0750 /etc/push-relay
install -o root -g pushrelay -m 0640 "$REMOTE_CFG" /etc/push-relay/config.json
chown -R pushrelay:pushrelay /var/lib/push-relay
chmod 0750 /var/lib/push-relay

# Start and locally verify push-relay before touching Caddy routing.
systemctl daemon-reload
systemctl enable push-relay.service
systemctl restart push-relay.service
systemctl is-active --quiet push-relay.service
python3 - <<'PY'
import json, time, urllib.request
cfg = json.load(open("/etc/push-relay/config.json", encoding="utf-8"))
deadline = time.time() + 12
last = None
while time.time() < deadline:
    try:
        with urllib.request.urlopen("http://127.0.0.1:18765/health", timeout=2) as r:
            d = json.loads(r.read().decode())
        assert d.get("ok") is True and d.get("service") == "push-relay"
        req = urllib.request.Request("http://127.0.0.1:18765/api/status", headers={"Authorization": "Bearer " + cfg["token"]})
        with urllib.request.urlopen(req, timeout=2) as r:
            s = json.loads(r.read().decode())
        assert s.get("ok") is True
        print("LOCAL_SERVICE_OK", json.dumps({"health": d, "status_ok": s["ok"]}))
        break
    except Exception as e:
        last = e
        time.sleep(0.25)
else:
    raise SystemExit("local push-relay verification failed: %r" % (last,))
PY

LISTEN_ADDRS="$(ss -H -lnt | awk '{print $4}' | grep ':18765$' || true)"
if [ -z "$LISTEN_ADDRS" ]; then
    echo "no listener on port 18765" >&2
    exit 1
fi
if printf '%s\n' "$LISTEN_ADDRS" | grep -Ev '^127\.0\.0\.1:18765$' >/dev/null; then
    echo "unexpected non-loopback listener: $LISTEN_ADDRS" >&2
    exit 1
fi
echo "LOOPBACK_LISTENER_OK 127.0.0.1:18765"

# Idempotently update only the target site block, before fallback handle.
cp -a "$CADDY" "$BACKUP"
echo "CADDY_BACKUP_CREATED $BACKUP"

CADDY_FILE="$CADDY" TARGET_DOMAIN="$DOMAIN" TMP_CADDY_FILE="$TMP_CADDY" python3 - <<'PY'
import os, re, stat

path = os.environ["CADDY_FILE"]
domain = os.environ["TARGET_DOMAIN"]
tmp = os.environ["TMP_CADDY_FILE"]
with open(path, "r", encoding="utf-8") as f:
    text = f.read()

site_re = re.compile(r"(?m)^[ \t]*" + re.escape(domain) + r"[ \t]*\{[ \t]*$")
matches = list(site_re.finditer(text))
if len(matches) != 1:
    raise SystemExit("expected exactly one site block for %s, found %d" % (domain, len(matches)))
start = matches[0].start()
open_brace = text.index("{", start)

depth = 0
in_quote = None
escaped = False
end = None
i = open_brace
while i < len(text):
    ch = text[i]
    if in_quote:
        if escaped:
            escaped = False
        elif ch == "\\":
            escaped = True
        elif ch == in_quote:
            in_quote = None
        i += 1
        continue
    if ch in ('"', "'"):
        in_quote = ch
        i += 1
        continue
    if ch == "#":
        nl = text.find("\n", i)
        i = len(text) if nl < 0 else nl + 1
        continue
    if ch == "{":
        depth += 1
    elif ch == "}":
        depth -= 1
        if depth == 0:
            end = i + 1
            break
    i += 1
if end is None:
    raise SystemExit("unclosed site block")

block = text[start:end]
push_re = re.compile(r"(?m)^[ \t]*handle_path[ \t]+/push/\*[ \t]*\{")
for m in push_re.finditer(text):
    if not (start <= m.start() < end):
        raise SystemExit("handle_path /push/* exists outside target site; refusing duplicate")

if not push_re.search(block):
    line_starts = []
    pos = 0
    for line in block.splitlines(True):
        line_starts.append((pos, line))
        pos += len(line)
    depth = 0
    fallback_at = None
    fallback_indent = "\t"
    for off, line in line_starts:
        stripped = line.strip()
        if depth == 1 and re.match(r"^handle[ \t]*\{[ \t]*$", stripped):
            fallback_at = start + off
            fallback_indent = line[:len(line) - len(line.lstrip())] or "\t"
            break
        code_part = line.split("#", 1)[0]
        depth += code_part.count("{") - code_part.count("}")
    if fallback_at is None:
        raise SystemExit("fallback handle { not found inside target site block")
    indent = fallback_indent
    snippet = (
        indent + "handle_path /push/* {\n"
        + indent + "\treverse_proxy 127.0.0.1:18765\n"
        + indent + "}\n\n"
    )
    new_text = text[:fallback_at] + snippet + text[fallback_at:]
else:
    new_text = text
    print("CADDY_PUSH_BLOCK_ALREADY_PRESENT (kept single copy)")

def extract_block(src, name_re):
    m = re.search(name_re, src)
    if not m:
        raise SystemExit("expected block missing: " + name_re)
    ob = src.index("{", m.start())
    d = 0
    for j in range(ob, len(src)):
        if src[j] == "{": d += 1
        elif src[j] == "}":
            d -= 1
            if d == 0:
                return src[m.start():j+1]
    raise SystemExit("unclosed block: " + name_re)

open_re = r"(?m)^[ \t]*openlist\.memoxx\.eu\.cc[ \t]*\{"
fclip_re = r"(?m)^[ \t]*handle_path[ \t]+/fclip/\*[ \t]*\{"
if extract_block(text, open_re) != extract_block(new_text, open_re):
    raise SystemExit("openlist block would change; aborting")
if extract_block(text, fclip_re) != extract_block(new_text, fclip_re):
    raise SystemExit("/fclip/* block would change; aborting")

mode = stat.S_IMODE(os.stat(path).st_mode)
with open(tmp, "w", encoding="utf-8", newline="") as f:
    f.write(new_text)
os.chmod(tmp, mode)
os.replace(tmp, path)
changed = (new_text != text)
print("CADDY_FILE_UPDATED changed=%s" % int(changed))
PY

if ! cmp -s "$BACKUP" "$CADDY"; then
    CADDY_CHANGED=1
fi

if ! caddy validate --config "$CADDY" --adapter caddyfile; then
    echo "caddy validate failed; restoring backup immediately" >&2
    on_err 1
fi
echo "CADDY_VALIDATE_OK"

if ! systemctl reload caddy; then
    echo "caddy reload failed; restoring backup immediately" >&2
    on_err 1
fi
sleep 1
systemctl is-active --quiet caddy
systemctl is-active --quiet push-relay.service

curl -fsS --max-time 10 --resolve "$DOMAIN:443:127.0.0.1" "https://$DOMAIN/push/health" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d.get("ok") is True and d.get("service")=="push-relay", d; print("CADDY_PUSH_HEALTH_OK", d)'

PUSH_BLOCK_COUNT="$(grep -Ec '^[[:space:]]*handle_path[[:space:]]+/push/\*[[:space:]]*\{' "$CADDY")"
if [ "$PUSH_BLOCK_COUNT" != "1" ]; then
    echo "expected exactly 1 /push/* handle_path block, got $PUSH_BLOCK_COUNT" >&2
    exit 1
fi

UFW_AFTER="$(ufw status 2>/dev/null | sha256sum || true)"
DOCKER_AFTER="$(docker ps -q 2>/dev/null | sort | tr '\n' ' ' || true)"
if [ "$UFW_BEFORE" != "$UFW_AFTER" ]; then
    echo "UFW rules changed unexpectedly" >&2
    exit 1
fi
if [ "$DOCKER_BEFORE" != "$DOCKER_AFTER" ]; then
    echo "Docker running containers changed unexpectedly" >&2
    exit 1
fi

echo "BACKUP_FILE=$BACKUP"
echo "SERVICE_ENABLED=$(systemctl is-enabled push-relay.service)"
echo "SERVICE_ACTIVE=$(systemctl is-active push-relay.service)"
echo "LISTENERS=$(ss -H -lnt | awk '{print $4}' | grep ':18765$' | tr '\n' ' ')"
echo "UFW_UNCHANGED=1 DOCKER_UNCHANGED=1 CADDY_ACTIVE=$(systemctl is-active caddy)"
'@

$remoteScriptContent = $remoteScriptContent.Replace("__SUFFIX__", $suffix)
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[IO.File]::WriteAllText($localSh, ($remoteScriptContent -replace '\r', ''), $utf8NoBom)
$cfgObj = [ordered]@{
    token = $secret.token
    port = 18765
    host = "127.0.0.1"
    db = "/var/lib/push-relay/messages.db"
}
[IO.File]::WriteAllText($localCfg, ($cfgObj | ConvertTo-Json -Compress), $utf8NoBom)
[IO.File]::WriteAllText($localHelper, ($helperPyContent -replace '\r', ''), $utf8NoBom)

$backupPath = $null
$serverBackupPath = $null
$dbBackupPath = $null
$defaultCountBefore = $null
$defaultMaxSeqBefore = $null
$defaultCountBeforeExplicit = $null
$defaultMaxSeqBeforeExplicit = $null
try {
    foreach ($pair in @(
        @($ServerPy, $remotePy),
        @($UnitFile, $remoteUnit),
        @($localCfg, $remoteCfg),
        @($localSh, $remoteSh),
        @($localHelper, $remoteHelper)
    )) {
        $src = [string]$pair[0]
        $dst = ("{0}:{1}" -f $remoteHost, [string]$pair[1])
        & scp @sshBase @scpPortArgs $src $dst
        if ($LASTEXITCODE -ne 0) { throw "scp failed for $src" }
    }

    Invoke-Remote "chmod 0700 '$remoteSh' && chmod 0600 '$remoteCfg' && chmod 0700 '$remoteHelper'"
    # Record default channel baseline before deployment/restart.
    $statsOut = & ssh @sshBase @sshPortArgs $remoteHost "python3 '$remoteHelper' stats" 2>&1
    if ($LASTEXITCODE -ne 0) { throw "Failed to query default channel stats before deployment" }
    $sm = [regex]::Match(($statsOut | Out-String), 'STATS_JSON=(\{[^\r\n]+\})')
    if (-not $sm.Success) { throw "Could not parse STATS_JSON: $statsOut" }
    $statsObj = $sm.Groups[1].Value | ConvertFrom-Json
    $defaultCountBeforeExplicit = [int]$statsObj.default_count
    $defaultMaxSeqBeforeExplicit = [int]$statsObj.default_max_seq
    Write-Host ("DEFAULT_BEFORE_EXPLICIT count=" + $defaultCountBeforeExplicit + " max_seq=" + $defaultMaxSeqBeforeExplicit)

    $prevEap = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        $out = & ssh @sshBase @sshPortArgs $remoteHost "bash '$remoteSh' '$Domain'" 2>&1
        $rc = $LASTEXITCODE
    }
    finally {
        $ErrorActionPreference = $prevEap
    }
    $out | ForEach-Object { Write-Host $_.ToString() }
    if ($rc -ne 0) { throw "Remote deployment failed with exit code $rc" }
    $outText = (($out | ForEach-Object { $_.ToString() }) -join [Environment]::NewLine) -replace "\r", ""
    $m = [regex]::Match($outText, '(?m)^BACKUP_FILE=(\S+)')
    if ($m.Success) { $backupPath = $m.Groups[1].Value }
    $ms = [regex]::Match($outText, '(?m)^SERVER_BACKUP_FILE=(\S+)')
    if ($ms.Success) { $serverBackupPath = $ms.Groups[1].Value }
    $mdb = [regex]::Match($outText, '(?m)^DB_BACKUP_FILE=(\S+)')
    if ($mdb.Success) { $dbBackupPath = $mdb.Groups[1].Value }
    $mdc = [regex]::Match($outText, 'DEFAULT_COUNT_BEFORE=(\d+)')
    if ($mdc.Success) { $defaultCountBefore = [int]$mdc.Groups[1].Value }
    $mdm = [regex]::Match($outText, 'DEFAULT_MAX_SEQ_BEFORE=(\d+)')
    if ($mdm.Success) { $defaultMaxSeqBefore = [int]$mdm.Groups[1].Value }
    if ($null -eq $defaultCountBeforeExplicit) {
        $defaultCountBeforeExplicit = $defaultCountBefore
        $defaultMaxSeqBeforeExplicit = $defaultMaxSeqBefore
    }
    Write-Host ("Server backup: " + $serverBackupPath)
    Write-Host ("SQLite backup: " + $dbBackupPath)
}
finally {
    Remove-Item -LiteralPath $localSh, $localCfg, $localHelper -Force -ErrorAction SilentlyContinue
    try { Invoke-Remote "rm -f '$remoteSh' '$remotePy' '$remoteUnit' '$remoteCfg'" } catch { }
}

# 5. Public end-to-end WSS + POST + status verification, baseline comparison,
#    isolated-channel cleanup, and full (Caddy + server.py) rollback on failure.
$verifyOk = $true
try {
    if (-not $SkipRemoteE2E) {
        & python -B $TestScript --remote --secrets $SecretFile
        if ($LASTEXITCODE -ne 0) { throw "Public WSS/HTTPS E2E test failed with exit code $LASTEXITCODE" }
    }
    $postPy = @'
import hashlib, json, ssl, sys, urllib.request, urllib.error
from pathlib import Path

baseline_file, domain = sys.argv[1], sys.argv[2]
items = json.loads(Path(baseline_file).read_text(encoding="utf-8"))
ctx = ssl.create_default_context()
results = []
for it in items:
    u = it["url"]
    try:
        with urllib.request.urlopen(u, timeout=20, context=ctx) as r:
            b = r.read()
            cur = {"status": r.status, "length": len(b), "sha256": hashlib.sha256(b).hexdigest()}
    except urllib.error.HTTPError as e:
        b = e.read()
        cur = {"status": e.code, "length": len(b), "sha256": hashlib.sha256(b).hexdigest()}
    if "openlist.memoxx.eu.cc" in u:
        same = cur["status"] == it["status"]
    else:
        same = cur["status"] == it["status"] and cur["sha256"] == it["sha256"]
    results.append({"url": u, "ok": same})
    print("BASELINE_COMPARE", u, "before=", it["status"], "after=", cur["status"], "hash_same=", cur["sha256"] == it["sha256"], "ok=", same)

with urllib.request.urlopen("https://%s/push/health" % domain, timeout=20, context=ctx) as r:
    h = json.loads(r.read().decode("utf-8"))
    print("PUBLIC_PUSH_HEALTH", h)
assert h.get("ok") is True and h.get("service") == "push-relay"
if not all(r["ok"] for r in results):
    raise SystemExit("baseline URL mismatch after deployment")
'@
    $postPy | python - $BaselineFile $Domain
    if ($LASTEXITCODE -ne 0) { throw "Baseline URL comparison failed" }
}
catch {
    $verifyOk = $false
    Write-Error "Post-deploy verification failed: $_" -ErrorAction Continue
}
finally {
    # Always clean isolated E2E test rows from both messages and scheduled_tasks (never touch sqlite_sequence).
    $cleanupOk = $false
    try {
        $dcBefore = if ($null -ne $defaultCountBeforeExplicit) { $defaultCountBeforeExplicit } else { $defaultCountBefore }
        $dmBefore = if ($null -ne $defaultMaxSeqBeforeExplicit) { $defaultMaxSeqBeforeExplicit } else { $defaultMaxSeqBefore }
        $prevEap2 = $ErrorActionPreference
        try {
            $ErrorActionPreference = 'Continue'
            $cOut = & ssh @sshBase @sshPortArgs $remoteHost "python3 '$remoteHelper' cleanup '$dcBefore' '$dmBefore'" 2>&1
            $cRc = $LASTEXITCODE
        }
        finally {
            $ErrorActionPreference = $prevEap2
        }
        try { Invoke-Remote "chown -R pushrelay:pushrelay /var/lib/push-relay" } catch { }
        $cText = ($cOut | ForEach-Object { $_.ToString() }) -join [Environment]::NewLine
        Write-Host $cText
        $cm = [regex]::Match($cText, 'CLEANUP_JSON=(\{[^\r\n]+\})')
        if ($cRc -eq 0 -and $cm.Success) {
            $cObj = $cm.Groups[1].Value | ConvertFrom-Json
            if ($cObj.ok) { $cleanupOk = $true }
        }
        if (-not $cleanupOk) {
            Write-Error "Test-channel cleanup or default-channel protection check failed (rc=$cRc)" -ErrorAction Continue
        }
    }
    catch {
        Write-Error "Cleanup step exception: $_" -ErrorAction Continue
    }
    if (-not $cleanupOk) { $verifyOk = $false }

    if (-not $verifyOk) {
        if ($backupPath) {
            Write-Host "Rolling back Caddy configuration due to verification failure: $backupPath"
            try {
                Invoke-Remote "cp -a '$backupPath' '/etc/caddy/Caddyfile.rollback' && mv -f '/etc/caddy/Caddyfile.rollback' '/etc/caddy/Caddyfile' && caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile && systemctl reload caddy"
            } catch {
                Write-Error "Caddy rollback failed: $_" -ErrorAction Continue
            }
        }
        if ($serverBackupPath) {
            Write-Host "Rolling back server.py from: $serverBackupPath and restarting push-relay"
            try {
                Invoke-Remote "cp -a '$serverBackupPath' '/opt/push-relay/server.py.rollback' && mv -f '/opt/push-relay/server.py.rollback' /opt/push-relay/server.py && systemctl restart push-relay.service"
                # Re-verify /health and /api/status after rollback (helper verify_local checks both).
                Invoke-Remote "python3 '$remoteHelper' verify_local"
            } catch {
                Write-Error "server.py rollback failed: $_" -ErrorAction Continue
            }
        }
    }
    try { Invoke-Remote "rm -f '$remoteHelper'" } catch { }
}
if (-not $verifyOk) { throw "Deployment aborted: verification failed; rollback and isolated test cleanup attempted" }

Write-Host "DEPLOY_SUCCESS"
Write-Host ("Secret file (local only): " + $SecretFile)
Write-Host ("Caddy backup: " + $backupPath)
Write-Host ("Server backup: " + $serverBackupPath)
Write-Host ("SQLite backup: " + $dbBackupPath)