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

$remoteSh = "/tmp/push-relay-deploy-$suffix.sh"
$remotePy = "/tmp/push-relay-server-$suffix.py"
$remoteUnit = "/tmp/push-relay-unit-$suffix.service"
$remoteCfg = "/tmp/push-relay-config-$suffix.json"

$remoteScriptContent = @'
#!/usr/bin/env bash
set -Eeuo pipefail

DOMAIN="38-76-172-228.sslip.io"
if [ $# -ge 1 ]; then DOMAIN="$1"; fi
CADDY="/etc/caddy/Caddyfile"
TS="$(date +%Y%m%d%H%M%S)"
BACKUP="$CADDY.bak.push-$TS"
if [ -e "$BACKUP" ]; then BACKUP="$BACKUP.$$"; fi
TMP_CADDY="$CADDY.push-tmp.$$"
CADDY_CHANGED=0

REMOTE_SH="/tmp/push-relay-deploy-__SUFFIX__.sh"
REMOTE_PY="/tmp/push-relay-server-__SUFFIX__.py"
REMOTE_UNIT="/tmp/push-relay-unit-__SUFFIX__.service"
REMOTE_CFG="/tmp/push-relay-config-__SUFFIX__.json"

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

on_err() {
    local rc=$?
    trap - ERR
    echo "DEPLOY_ERROR rc=$rc line=$1" >&2
    rollback_caddy
    exit "$rc"
}
trap 'on_err $LINENO' ERR
trap 'rm -f "$TMP_CADDY" "$CADDY.restore.$$" "$REMOTE_SH" "$REMOTE_PY" "$REMOTE_UNIT" "$REMOTE_CFG"' EXIT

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
mkdir -p /opt/push-relay /etc/push-relay /var/lib/push-relay
if [ -f /opt/push-relay/server.py ]; then
    cp -a /opt/push-relay/server.py "/opt/push-relay/server.py.bak.$TS"
fi

install -o root -g root -m 0644 "$REMOTE_PY" /opt/push-relay/server.py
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
    rollback_caddy
    exit 1
fi
echo "CADDY_VALIDATE_OK"

if ! systemctl reload caddy; then
    echo "caddy reload failed; restoring backup immediately" >&2
    rollback_caddy
    exit 1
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

$backupPath = $null
try {
    foreach ($pair in @(
        @($ServerPy, $remotePy),
        @($UnitFile, $remoteUnit),
        @($localCfg, $remoteCfg),
        @($localSh, $remoteSh)
    )) {
        $src = [string]$pair[0]
        $dst = ("{0}:{1}" -f $remoteHost, [string]$pair[1])
        & scp @sshBase @scpPortArgs $src $dst
        if ($LASTEXITCODE -ne 0) { throw "scp failed for $src" }
    }

    Invoke-Remote "chmod 0700 '$remoteSh' && chmod 0600 '$remoteCfg'"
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
    $m = [regex]::Match(($out | Out-String), 'BACKUP_FILE=(\S+)')
    if ($m.Success) { $backupPath = $m.Groups[1].Value }
}
finally {
    Remove-Item -LiteralPath $localSh, $localCfg -Force -ErrorAction SilentlyContinue
    try { Invoke-Remote "rm -f '$remoteSh' '$remotePy' '$remoteUnit' '$remoteCfg'" } catch { }
}

# 5. Public end-to-end WSS + POST + status verification, and baseline comparison.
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
    if (-not $verifyOk -and $backupPath) {
        Write-Host "Rolling back Caddy configuration due to verification failure: $backupPath"
        Invoke-Remote "cp -a '$backupPath' '/etc/caddy/Caddyfile.rollback' && mv -f '/etc/caddy/Caddyfile.rollback' '/etc/caddy/Caddyfile' && caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile && systemctl reload caddy"
    }
}
if (-not $verifyOk) { throw "Deployment aborted and Caddy rollback attempted" }

Write-Host "DEPLOY_SUCCESS"
Write-Host ("Secret file (local only): " + $SecretFile)
Write-Host ("Caddy backup: " + $backupPath)
