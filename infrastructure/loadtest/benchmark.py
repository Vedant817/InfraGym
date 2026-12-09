#!/usr/bin/env python3
"""Warm-latency benchmark for the read paths.

    python infrastructure/loadtest/benchmark.py

Times a fixed number of requests per endpoint against a running stack and
prints a markdown table plus a JSON summary. Standard library only, so it runs
wherever Python does with no install step.

The numbers are end-to-end over the host port: gateway authentication, the
downstream query, and the JSON serialization. They are for comparing revisions
on the same machine, not for quoting as absolute capacity -- use the k6 profile
inside the compose network for that.
"""
import json
import statistics
import sys
import time
import urllib.error
import urllib.request

BASE = __import__("os").environ.get("BASE_URL", "http://localhost:8080")
# A fresh account per run unless one is named: the gateway's per-user budget would
# otherwise be shared with the previous run and answer 429 partway through.
USER = __import__("os").environ.get("BENCH_USER", f"bench-{int(time.time())}")
PASSWORD = __import__("os").environ.get("BENCH_PASSWORD", "benchmark-long-password")
RUNS = int(__import__("os").environ.get("BENCH_RUNS", "5"))
# The gateway replenishes one request per second per user; pacing the reads keeps
# the benchmark under that budget without changing the measured request itself.
PACE_SECONDS = float(__import__("os").environ.get("BENCH_PACE_SECONDS", "1.05"))


def call(path, method="GET", body=None, token=None):
    data = None if body is None else json.dumps(body).encode()
    last = None
    # Docker Desktop's Windows port proxy occasionally resets a fresh
    # connection; every call here is idempotent, so retry before failing.
    for attempt in range(4):
        request = urllib.request.Request(BASE + path, data=data, method=method)
        request.add_header("Content-Type", "application/json")
        if token:
            request.add_header("Authorization", "Bearer " + token)
        try:
            with urllib.request.urlopen(request, timeout=30) as response:
                return response.status, json.loads(response.read() or b"null")
        except urllib.error.HTTPError as error:
            return error.code, None
        except (urllib.error.URLError, ConnectionError, TimeoutError) as error:
            last = error
            time.sleep(0.5 * (attempt + 1))
    raise SystemExit(f"{method} {path} failed after retries: {last}")


def sign_in():
    status, body = call("/api/v1/auth/register", "POST",
                        {"username": USER, "password": PASSWORD, "displayName": "Benchmark"})
    if status != 200:
        status, body = call("/api/v1/auth/login", "POST",
                            {"username": USER, "password": PASSWORD})
    if status != 200 or not body:
        sys.exit(f"Could not obtain a session ({status}); is the stack running?")
    return body["token"]


def measure(token, name, path):
    samples = []
    for _ in range(RUNS):
        started = time.perf_counter()
        status, _body = call(path, token=token)
        elapsed = (time.perf_counter() - started) * 1000
        if status != 200:
            sys.exit(f"{name}: expected 200, got {status}")
        samples.append(elapsed)
        time.sleep(PACE_SECONDS)
    samples.sort()
    return {
        "endpoint": name,
        "path": path,
        "runs": len(samples),
        "min_ms": round(samples[0], 1),
        "median_ms": round(statistics.median(samples), 1),
        "p95_ms": round(samples[min(len(samples) - 1, int(len(samples) * 0.95))], 1),
        "max_ms": round(samples[-1], 1),
    }


def main():
    token = sign_in()
    rows = [
        measure(token, "problem catalog", "/api/v1/problems"),
        measure(token, "problem detail", "/api/v1/problems/url-shortener"),
        measure(token, "problem leaderboard", "/api/v1/problems/url-shortener/leaderboard"),
        measure(token, "global leaderboard", "/api/v1/leaderboard"),
        measure(token, "design list", "/api/v1/designs"),
        measure(token, "run list", "/api/v1/submissions"),
        measure(token, "catalog stats", "/api/v1/problems/stats"),
    ]
    print("| Endpoint | Runs | Median | p95 | Max |")
    print("| --- | ---: | ---: | ---: | ---: |")
    for row in rows:
        print(f"| {row['endpoint']} | {row['runs']} | {row['median_ms']} ms "
              f"| {row['p95_ms']} ms | {row['max_ms']} ms |")
    print()
    print(json.dumps(rows, indent=2))


if __name__ == "__main__":
    main()
