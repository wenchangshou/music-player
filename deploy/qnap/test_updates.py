#!/usr/bin/env python3
"""Local QNAP update regression, using only a throwaway account, key, data and feed.

Example (the image must already be in the local Docker engine)::

    python3 deploy/qnap/test_updates.py --image listening-room:0.8.6-ota1-amd64 \
        --root /tmp/app-layout --next-server /tmp/server-0.8.7

The next server must report version 0.8.7 and support the same update API.
Omit it to test staging, rejection and rollback without a successful promotion.
When --root already contains the new player, pass --current-js with the
original image's app.js to test promotion of the exact new assets.
"""
import argparse
import base64
from contextlib import closing, contextmanager
import hashlib
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
from urllib.parse import urlsplit


API = "/admin/api/qnap-update"
CHANNEL = "/updates/qnap/amd64/"
MIX = dict(familiar=45, rediscover=35, explore=20, taste="recent", fatigue="gentle")


def require(ok, message):
    if not ok:
        raise AssertionError(message)


def wait(test, label, timeout=90):
    deadline = time.monotonic() + timeout
    last = ""
    while time.monotonic() < deadline:
        try:
            value = test()
            if value:
                return value
        except (OSError, http.client.HTTPException) as exc:
            # The listening socket can disappear briefly while upgrading.
            last = str(exc)
        time.sleep(0.25)
    raise TimeoutError(f"{label} timed out. {last}")


def port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


class Feed(ThreadingHTTPServer):
    """Never expose the key directory or list the underlying filesystem."""

    def __init__(self, root):
        super().__init__(("127.0.0.1", 0), Handler)
        self.root = root / "qnap" / "amd64"
        self.requests = []
        self.fault = ""


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        path = urlsplit(self.path).path
        name = path.removeprefix(CHANNEL)
        if not path.startswith(CHANNEL) or not re.fullmatch(r"latest[.]json|[a-f0-9]{64}[.]tar[.]gz", name):
            return self.send_error(404)
        try:
            data = (self.server.root / name).read_bytes()
        except FileNotFoundError:
            return self.send_error(404)
        fault = self.server.fault
        self.server.requests.append((fault, name))
        if name == "latest.json" and fault == "unpublished":
            return self.send_error(404)
        if name == "latest.json" and fault == "signature":
            wire = json.loads(data)
            wire["signature"] = base64.b64encode(bytes(64)).decode()
            data = json.dumps(wire).encode()
        if name.endswith(".tar.gz") and fault == "archive":
            data = data[:-1] + bytes([data[-1] ^ 1])
        self.send_response(200)
        self.send_header("Content-Type", "application/json" if name == "latest.json" else "application/gzip")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)


def publish(args, temp, version, *, broken=False):
    app = temp / "app"
    if broken:
        (app / "server").write_text("#!/bin/sh\nexit 1\n")
    elif args.next_server:
        shutil.copyfile(args.next_server, app / "server")
    (app / "server").chmod(0o755)
    script = app / "assets/app.js"
    if broken or not args.current_js:
        script.write_bytes(f"// Test build {version}\n".encode() + (args.root / "assets/app.js").read_bytes())
    subprocess.run([sys.executable, "-B", args.publisher, "build", "--root", app,
                    "--arch", "amd64", "--version", version, "--private-key", temp / "key.pem",
                    "--output", temp / "feed", "--notes", f"QNAP local test {version}"],
                   check=True, stdout=subprocess.DEVNULL)
    manifest = json.loads((temp / "feed/qnap/amd64/latest.json").read_bytes())
    payload = json.loads(base64.b64decode(manifest["payload"], validate=True))
    return payload["sha256"], hashlib.sha256(script.read_bytes()).hexdigest()


class Room:
    def __init__(self, temp, image, feed):
        self.temp = temp
        self.image = image
        self.feed = feed
        self.port = port()
        self.cookie = ""
        self.last = None

    @contextmanager
    def run(self):
        origin = f"http://127.0.0.1:{self.feed.server_port}"
        container = subprocess.check_output([
            "docker", "run", "-d", "--name", "lr-qnap-test-" + secrets.token_hex(6),
            "--pull=never", "--user", f"{os.getuid()}:{os.getgid()}", "--network", "host",
            "--memory=1024m", "--cap-drop", "ALL", "--security-opt", "no-new-privileges",
            "--no-healthcheck", "--mount", f"type=bind,src={self.temp}/data,dst=/data",
            "--mount", f"type=bind,src={self.temp}/key.pub,dst=/etc/listening-room/update.pub,readonly",
            "-e", "WEB_PLAYER_HOST=127.0.0.1", "-e", f"WEB_PLAYER_PORT={self.port}",
            "-e", f"LR_QNAP_UPDATE_ORIGIN={origin}", "-e", "DEFAULT_WEBDAV_URL=",
            "-e", "HTTP_PROXY=http://127.0.0.1:1", "-e", "HTTPS_PROXY=http://127.0.0.1:1",
            "-e", "NO_PROXY=127.0.0.1,localhost", self.image,
        ], text=True).strip()
        require(re.fullmatch("[a-f0-9]{64}", container), "Invalid test container ID")
        try:
            wait(self.healthy, "Home startup")
            yield
        except BaseException:
            print("Last update state:", self.last, "feed requests:", self.feed.requests[-6:], file=sys.stderr)
            subprocess.run(["docker", "logs", "--tail", "25", container], check=False)
            raise
        finally:
            subprocess.run(["docker", "stop", "-t", "15", container], check=False, stdout=subprocess.DEVNULL)
            subprocess.run(["docker", "rm", "-f", container], check=True, stdout=subprocess.DEVNULL)

    def http(self, path=API, payload=None, *, auth=True, csrf=True, expected=(200,)):
        headers = {"Content-Type": "application/json"}
        if auth and self.cookie:
            headers["Cookie"] = self.cookie
        if csrf and path == API:
            headers["X-QNAP-Update"] = "1"
        with closing(http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)) as conn:
            method = "GET" if payload is None else "POST"
            conn.request(method, path, None if payload is None else json.dumps(payload), headers)
            response = conn.getresponse()
            body = response.read()
            require(response.status in expected, f"{method} {path} returned {response.status}, expected {expected}")
            if path == "/account/setup":
                self.cookie = response.getheader("Set-Cookie", "").split(";")[0]
                require(self.cookie, "No session cookie returned")
            if path == "/app.js":
                return hashlib.sha256(body).hexdigest()
            if path == "/health":
                return response.getheader("X-Server-Version", "") if json.loads(body)["ok"] else ""
            return json.loads(body) if body else {}

    def healthy(self):
        return self.http("/health", auth=False)

    def state(self, expected, **fields):
        data = self.http(expected=(200, 503))
        self.last = {k: data.get(k) for k in ["state", "currentVersion", "version", "message", "busy"]}
        if data.get("enabled") and data.get("state") == expected and all(data.get(k) == v for k, v in fields.items()):
            return data

    def create(self):
        self.http("/account/setup", {"username": "qnap_test", "password": secrets.token_urlsafe(20), "name": "Fixture"})
        self.http("/api/control", dict(op="library", action="personal-tuning", expectedVersion=0, tuning=MIX))

    def verify(self, version, js_digest):
        require(self.healthy().split("-")[0] == version, f"Expected healthy server {version}")
        require(self.http()["currentVersion"] == version, f"Supervisor disagrees with server {version}")
        require(self.http("/app.js") == js_digest, f"Incorrect web bundle for {version}")
        settings = self.http("/api/control", dict(op="profile-sync"))["tuning"]
        require(all(settings[k] == v for k, v in MIX.items()), "Account data changed")

    def upgrade(self, version, digest):
        wait(lambda: self.state("ready", version=version, sha256=digest, busy=False), "verified update ready")
        self.http(payload=dict(action="upgrade", version=version, sha256=digest), expected=(200, 202))

    def check(self, fault, wait_for, requested_file):
        self.feed.fault = fault
        at = len(self.feed.requests)
        self.http(payload={"action": "check"}, expected=(200, 202))
        wait(lambda: (fault, requested_file) in self.feed.requests[at:] and self.state(wait_for),
             f"check {fault or 'genuine'} update")


def exercise(args, temp, feed, digest, next_js):
    room = Room(temp, args.image, feed)
    current, current_js = "0.8.6", hashlib.sha256((args.current_js or args.root / "assets/app.js").read_bytes()).hexdigest()
    with room.run():
        room.http(auth=False, expected=(401, 403))
        room.http(payload={"action": "check"}, auth=False, expected=(401, 403))
        room.create()
        room.http(payload={"action": "check"}, csrf=False, expected=(403,))
        ready = wait(lambda: room.state("ready", version="0.8.7", sha256=digest, busy=False), "automatic check")
        require(ready.get("lastChecked", 0) > 0, "Missing last check time")
        require(("", digest + ".tar.gz") in feed.requests, "No automatic download")
        stale = ("0" if digest[0] != "0" else "1") + digest[1:]
        room.http(payload=dict(action="upgrade", version="0.8.7", sha256=stale), expected=(400, 409))
        time.sleep(1)
        room.verify(current, current_js)
        print("PASS automatic signed download, authentication, CSRF, stale digest and no unattended install", flush=True)
        room.check("unpublished", "ready", "latest.json")
        require(room.state("ready", version="0.8.7"), "Cached release lost during a temporary feed outage")
        feed.fault = ""
        if args.next_server:
            room.upgrade("0.8.7", digest)
            wait(lambda: room.healthy().startswith("0.8.7") and room.http().get("currentVersion") == "0.8.7",
                 "promotion to 0.8.7")
            current, current_js = "0.8.7", next_js
            room.verify(current, current_js)
            print("PASS explicit upgrade preserved the session and account settings, web assets switched", flush=True)
        else:
            print("SKIP successful promotion without --next-server", flush=True)

    with room.run():
        room.verify(current, current_js)
        print("PASS container recreation preserved the active application and account", flush=True)
        # Allow the startup timer to finish before requesting manual checks.
        time.sleep(7)
        if args.next_server:
            room.check("unpublished", "unpublished", "latest.json")
            room.verify(current, current_js)
            print("PASS unpublished feed leaves playback available and reports a neutral waiting state", flush=True)
        digest, _ = publish(args, temp, "0.8.8", broken=True)
        # A bad signature must leave an existing verified cache (when a
        # successful promotion is skipped) usable and unchanged.
        room.check("signature", "error" if args.next_server else "ready", "latest.json")
        if not args.next_server:
            require(room.state("ready", version="0.8.7"), "Lost the verified package after a bad signature")
        require(("signature", digest + ".tar.gz") not in feed.requests, "Untrusted manifest triggered a download")
        room.check("archive", "error", digest + ".tar.gz")
        room.verify(current, current_js)
        print("PASS rejected tampered signature and corrupted archive without interrupting the server", flush=True)
        room.check("", "ready", digest + ".tar.gz")
        room.upgrade("0.8.8", digest)
        wait(lambda: room.state("rollback", currentVersion=current), "unhealthy release rollback", timeout=150)
        room.verify(current, current_js)
        print(f"PASS failed startup restored {current}, assets, original session and account settings", flush=True)
    with room.run():
        time.sleep(7)
        require(room.state("rollback", currentVersion=current), "Automatic check re-offered a known failed release")
        room.verify(current, current_js)
        snapshot = temp / "data/.lr-updates"
        marker = json.loads((snapshot / "backup.json").read_bytes())
        require(marker["version"] == current, "Incorrect backup version")
        for database in ["web_player.sqlite3", "web_accounts.sqlite3", "library_mirror.sqlite3", "relay_mirror.db"]:
            require((snapshot / marker["directory"] / database).stat().st_size > 0, f"Missing {database} backup")
        print("PASS retained the verified database snapshot and rollback state across a restart", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image", required=True)
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--publisher", type=Path, default=Path(__file__).resolve().parents[2] / "scripts/publish_qnap.py")
    parser.add_argument("--next-server", type=Path)
    parser.add_argument("--current-js", type=Path, help="Original app.js in the installed 0.8.6 image")
    args = parser.parse_args()
    require(not args.root.is_symlink() and args.root.is_dir(), "Use an isolated application root")
    if args.current_js:
        require(not args.current_js.is_symlink() and args.current_js.is_file(), "Use the original 0.8.6 app.js file")
    if args.next_server:
        require(not args.next_server.is_symlink() and args.next_server.is_file(), "Use a regular 0.8.7 server binary")
    with tempfile.TemporaryDirectory(prefix="lr-qnap-local-", dir="/tmp") as directory:
        temp = Path(directory)
        (temp / "data").mkdir()
        shutil.copytree(args.root, temp / "app", symlinks=True)
        require(not any(p.is_symlink() for p in (temp / "app").rglob("*")), "Unexpected application symlink")
        subprocess.run([sys.executable, "-B", args.publisher, "init-key",
                        "--private-key", temp / "key.pem", "--public-key", temp / "key.pub"],
                       check=True, stdout=subprocess.DEVNULL)
        digest, next_js = publish(args, temp, "0.8.7")
        with Feed(temp / "feed") as feed:
            server = threading.Thread(target=feed.serve_forever, daemon=True)
            server.start()
            try:
                exercise(args, temp, feed, digest, next_js)
            finally:
                feed.shutdown()
                server.join()


if __name__ == "__main__":
    main()
