#!/usr/bin/env python3
"""Set system clock from HTTPS Date headers when NTP/UDP 123 is blocked.

Pure stdlib, runs briefly from a systemd timer every 15 minutes (no resident process).
"""
import email.utils
import http.client
import statistics
import subprocess
import sys
import time

SOURCES = [
    ("www.aliyun.com", "/"),
    ("www.baidu.com", "/"),
    ("www.cloudflare.com", "/"),
    ("www.microsoft.com", "/"),
]

def measure_once(host, path):
    conn = http.client.HTTPSConnection(host, 443, timeout=5)
    try:
        t0 = time.time()
        conn.request("HEAD", path, headers={"User-Agent": "pushgo-time-sync/1.0", "Connection": "close"})
        resp = conn.getresponse()
        hdr = resp.getheader("Date")
        # Drain a tiny prefix or close early; HEAD responses have no body.
        t1 = time.time()
        resp.close()
        if not hdr:
            raise ValueError("missing Date header")
        dt = email.utils.parsedate_to_datetime(hdr)
        remote_sec = dt.timestamp()  # Start of the integer second stated in the Date header.
        rtt = t1 - t0
        # Midpoint of request approximates remote send time; header value is floor(second), midpoint +0.5s.
        offset = (remote_sec + 0.5) - ((t0 + t1) / 2.0)
        return offset, rtt
    finally:
        conn.close()

def main():
    apply = "--apply" in sys.argv
    samples = []
    for host, path in SOURCES:
        try:
            offset, rtt = measure_once(host, path)
            samples.append(offset)
            print("SOURCE_OK host=%s rtt_ms=%.0f offset_sec=%.3f" % (host, rtt * 1000, offset), flush=True)
        except Exception as e:
            print("SOURCE_FAIL host=%s err=%s" % (host, type(e).__name__), flush=True)
    if len(samples) < 2:
        print("TIME_SYNC_ABORT too_few_sources=%d" % len(samples), flush=True)
        return 1
    med = statistics.median(samples)
    spread = max(samples) - min(samples)
    print("TIME_SYNC_MEASURE count=%d median_offset_sec=%.3f spread_sec=%.3f" % (len(samples), med, spread), flush=True)
    if spread > 2.5 or abs(med) > 3600:
        print("TIME_SYNC_ABORT inconsistent_offset spread=%.3f" % spread, flush=True)
        return 1
    if abs(med) < 1.2:
        print("TIME_SYNC_OK within_tolerance", flush=True)
        return 0
    if not apply:
        print("TIME_SYNC_DRY_RUN offset_sec=%.3f" % med, flush=True)
        return 0
    target = time.time() + med
    subprocess.run(["date", "-u", "-s", "@%.3f" % target], check=True, stdout=subprocess.DEVNULL)
    after = []
    for host, path in SOURCES[:3]:
        try:
            off2, _ = measure_once(host, path)
            after.append(off2)
        except Exception:
            pass
    after_med = statistics.median(after) if after else 0.0
    print("TIME_SYNC_APPLIED remaining_offset_sec=%.3f" % after_med, flush=True)
    return 0

if __name__ == "__main__":
    sys.exit(main())
