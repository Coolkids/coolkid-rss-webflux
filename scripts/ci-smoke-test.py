#!/usr/bin/env python3
"""Validate the packaged app with dedicated MongoDB and Redis test services.

Never point this script at production services: it creates a synthetic feed.
No external RSS source, downloader, AI API, credentials or secrets are needed.
"""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import re
from pathlib import Path
import socket
import subprocess
import sys
import threading
import time
import urllib.request
import uuid

ROOT = Path(__file__).resolve().parents[1]
JAR = ROOT / "target/coolkid-rss.jar"
LOG = ROOT / "target/ci-startup.log"
HTTP = urllib.request.build_opener(urllib.request.ProxyHandler({}))


class FeedHandler(BaseHTTPRequestHandler):
    def do_GET(self):
        payload = b'''<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0"><channel>
<title>CI RSS fixture</title><link>http://localhost/</link><description>Offline test feed</description>
<item><title>CI test record</title><link>http://localhost/item</link>
<guid isPermaLink="false">ci-fixture-record</guid><description>Smoke test</description></item>
<item><title>Expired fixture</title><link>http://localhost/old</link>
<pubDate>Sat, 01 Jan 2000 00:00:00 GMT</pubDate></item>
</channel></rss>'''
        self.send_response(200)
        self.send_header("Content-Type", "application/rss+xml")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, *_):
        pass


def request(base, path, data=None):
    body = json.dumps(data).encode() if data is not None else None
    req = urllib.request.Request(base + path, data=body, headers={"Content-Type": "application/json"})
    with HTTP.open(req, timeout=5) as response:
        result = json.load(response)
    if result.get("code") != 200:
        raise RuntimeError(f"API {path} returned {result!r}")
    return result.get("data")


def redis_command(*args):
    """Small RESP client for a disposable Redis instance, no third-party package."""
    host = os.environ["CRW_REDIS_HOST"]
    port = int(os.environ.get("CRW_REDIS_PORT", "6379"))
    db = os.environ.get("CRW_REDIS_DB", "1")
    password = os.environ.get("CRW_REDIS_PW", "")
    with socket.create_connection((host, port), timeout=5) as conn, conn.makefile("rb") as response:
        def execute(*parts):
            encoded = [str(part).encode() for part in parts]
            conn.sendall(f"*{len(encoded)}\r\n".encode() + b"".join(
                f"${len(part)}\r\n".encode() + part + b"\r\n" for part in encoded))
            line = response.readline()
            if not line:
                raise RuntimeError("Redis connection closed")
            tag, value = line[:1], line[1:-2]
            if tag == b"-":
                raise RuntimeError(value.decode(errors="replace"))
            if tag == b":":
                return int(value)
            if tag == b"+":
                return value.decode()
            if tag == b"$":
                length = int(value)
                if length == -1:
                    return None
                data = response.read(length)
                response.read(2)
                return data.decode()
            raise RuntimeError(f"Unexpected Redis response: {line!r}")
        if password:
            execute("AUTH", password)
        execute("SELECT", db)
        return execute(*args)


def wait_for(process, fn, description, timeout):
    deadline = time.monotonic() + timeout
    last_error = "condition not met"
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError(f"Application exited with code {process.returncode}")
        try:
            result = fn()
            if result:
                return result
        except (OSError, ValueError, RuntimeError) as exc:
            last_error = str(exc)
        time.sleep(1)
    raise RuntimeError(f"Timed out waiting for {description}: {last_error}")


def stop(process):
    if process and process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=15)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=5)


def run():
    # Hard guard: use only locally provisioned test DB/Redis endpoints.
    # This script intentionally writes a synthetic feed; never use production.
    from urllib.parse import urlparse
    mongo = urlparse(os.environ.get("CRW_MONGODB_URL", ""))
    if (mongo.scheme != "mongodb" or mongo.hostname not in {"127.0.0.1", "localhost"}
            or mongo.path != "/coolkid_rss_ci" or mongo.username or mongo.password
            or os.environ.get("CRW_REDIS_HOST") not in {"localhost", "127.0.0.1"}):
        raise RuntimeError("Smoke test requires local, disposable coolkid_rss_ci MongoDB and Redis")
    if not JAR.is_file():
        raise RuntimeError(f"Jar not found: {JAR}")
    fixture = ThreadingHTTPServer(("127.0.0.1", 0), FeedHandler)
    thread = threading.Thread(target=fixture.serve_forever, daemon=True)
    thread.start()
    # Bind to an unused local HTTP port; no fixed external service exposure.
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    base = f"http://127.0.0.1:{port}/coolkid-rss"
    name = f"ci-fixture-{uuid.uuid4()}"
    fixture_url = f"http://127.0.0.1:{fixture.server_port}/{name}.xml"
    app = None
    LOG.parent.mkdir(exist_ok=True)
    try:
        with LOG.open("wb") as log:
            app = subprocess.Popen(["java", "-jar", str(JAR),
                                    "--server.address=127.0.0.1", f"--server.port={port}",
                                    "--coolkidrss.devmode=false"],
                                   cwd=ROOT, stdout=log, stderr=subprocess.STDOUT)
            def feeds():
                result = request(base, "/api/feed/getFeedList?full=true")
                if not isinstance(result, list):
                    raise RuntimeError("Feed list is not a JSON array")
                return result
            wait_for(app, lambda: isinstance(feeds(), list), "readiness HTTP/MongoDB", 120)
            def healthy():
                with HTTP.open(base + "/health", timeout=5) as response:
                    return json.load(response) == dict.fromkeys(
                        ("status", "mongodb", "redis", "scheduler"), "UP")
            wait_for(app, healthy, "MongoDB, Redis and scheduler health", 30)
            print("Application startup and HTTP/MongoDB query succeeded", flush=True)
            request(base, "/api/feed/save", {"feedName": name, "feedUrl": fixture_url,
                    "feedType": "OTHER", "feedCrontab": 30, "status": 1, "sortOn": 1})
            def refreshed():
                for feed in feeds():
                    if feed.get("feedName") == name and int(feed.get("unRead", 0)) == 2:
                        return feed
                return None
            feed = wait_for(app, refreshed, "scheduled local RSS refresh and record persistence", 120)
            print("Feed scheduling, Redis, RSS parsing and MongoDB persistence succeeded", flush=True)
            # Model a lost scheduling entry after a Redis failure. Remove only
            # the synthetic feed created by this test, never the shared key.
            feed_id = feed["feedId"]
            if not isinstance(feed_id, str):
                raise RuntimeError(f"Feed ID must remain a string: {feed_id!r}")
            for field in ("feedLastUpdate", "feedNextUpdate"):
                if not isinstance(feed.get(field), str) or not re.fullmatch(r"\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}", feed[field]):
                    raise RuntimeError(f"Unexpected {field} format: {feed.get(field)!r}")
            page = request(base, "/api/feed/getFeedRecord", {"feedId": feed_id, "page": 1, "pageSize": 15})
            for field in ("current", "size", "total", "pages"):
                if not isinstance(page.get(field), str):
                    raise RuntimeError(f"Page {field} must remain a string: {page.get(field)!r}")
            if int(page["total"]) < 1:
                raise RuntimeError("Persisted feed record missing from page")
            print("HTTP compatibility: feed ID/date format and Page Long-as-string preserved", flush=True)
            def set_retention(months, expected):
                request(base, "/api/feed/save", {**feed, "retentionMonths": months})
                request(base, "/api/feed/flush", {"feedId": feed_id})
                current = next(f for f in feeds() if f["feedId"] == feed_id)
                if current.get("retentionMonths") != months or int(current["unRead"]) != expected:
                    raise RuntimeError(f"Unexpected retention or unread count: {current!r}")

            with HTTP.open(base + "/api/feed/unread", timeout=10) as stream:
                def expect_count(expected):
                    for line in stream:
                        if line.startswith(b"data:"):
                            counts = json.loads(line[5:])
                            if counts.get(feed_id, 0) != expected:
                                raise RuntimeError(f"Unexpected SSE counts: {counts!r}")
                            return
                    raise RuntimeError("Unread stream closed unexpectedly")

                expect_count(2)
                set_retention(3, 1)
                expect_count(1)
                set_retention(None, 2)
                expect_count(2)
                request(base, "/api/feed/allRead?feedId=" + feed_id)
                expect_count(0)
            print("Retention, clearing the limit and live unread counts passed", flush=True)
            key = "coolkidrss:rss:update:schedule"
            def planned():
                score = redis_command("ZSCORE", key, feed_id)
                return score if score is not None and float(score) > time.time() * 1000 else None
            wait_for(app, planned, "future Redis schedule", 20)
            if redis_command("ZREM", key, feed_id) != 1:
                raise RuntimeError("Test feed schedule not found for recovery check")
            wait_for(app, planned, "MongoDB to Redis schedule recovery", 100)
            print("Lost feed schedule automatically restored", flush=True)
    finally:
        stop(app)
        fixture.shutdown()
        fixture.server_close()
        thread.join(timeout=5)


if __name__ == "__main__":
    try:
        run()
    except Exception as exc:
        print(f"Smoke test failed: {exc}", file=sys.stderr)
        if LOG.exists():
            print(LOG.read_text(errors="replace")[-15000:], file=sys.stderr)
        sys.exit(1)
