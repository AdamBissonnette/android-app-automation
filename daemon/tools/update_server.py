#!/usr/bin/env python3
"""Serves the daemon jar (and optionally config.json) to phones that run aaa-daemon, for their Update button.

Endpoints (GET only): /manifest.json, /aaa-daemon.jar, and /config.json when started with --config.
Every request must carry X-AAA-Time and X-AAA-Auth = HMAC-SHA256(token, "GET\n<path>\n<time>") with the shared token;
the token itself is never sent. The manifest is signed with the same token, so a phone only installs what you served.
Use serve_update.sh rather than running this directly.
"""
import argparse
import hashlib
import hmac
import http.server
import json
import os
import secrets
import socketserver
import sys
import time

SKEW = 300


def fingerprint(token):
    """A short value that tells two copies of a token apart without revealing it."""
    return hashlib.sha256(token.encode()).hexdigest()[:8]


def load_token(path, create):
    if os.path.exists(path):
        token = open(path).read().strip()
        if len(token) < 16:
            sys.exit("%s is too short to be a token; delete it to make a new one" % path)
        return token
    if not create:
        sys.exit("no token at %s" % path)
    token = secrets.token_hex(32)
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "w") as f:
        f.write(token + "\n")
    print("made a new token in %s" % path, file=sys.stderr)
    return token


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(65536), b""):
            h.update(block)
    return h.hexdigest()


def hmac_hex(token, message):
    return hmac.new(token.encode(), message.encode(), hashlib.sha256).hexdigest()


def build_manifest(token, jar, version, config):
    sha, size = sha256(jar), os.path.getsize(jar)
    cfg = "-"
    body = {"version": version, "sha256": sha, "size": size}
    if config:
        csha, csize = sha256(config), os.path.getsize(config)
        body["config"] = {"sha256": csha, "size": csize}
        cfg = "%s:%d" % (csha, csize)
    body["signature"] = hmac_hex(token, "aaa-manifest-v1\n%s\n%s\n%d\n%s" % (version, sha, size, cfg))
    return body


class Handler(http.server.BaseHTTPRequestHandler):
    server_version = "aaa-update"
    cfg = None  # set in main

    def log_message(self, fmt, *args):  # never log headers; the request line holds no secret
        sys.stderr.write("%s %s %s\n" % (time.strftime("%H:%M:%S"), self.client_address[0], fmt % args))

    def reply(self, code, body, ctype="application/json"):
        if isinstance(body, (dict, list)):
            body = json.dumps(body).encode()
        elif isinstance(body, str):
            body = body.encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def authorized(self, path):
        token = load_token(self.cfg["token_file"], False)
        t, sig = self.headers.get("X-AAA-Time", ""), self.headers.get("X-AAA-Auth", "")
        if not t.isdigit() or not hmac.compare_digest(sig, hmac_hex(token, "GET\n%s\n%s" % (path, t))):
            self.reply(401, {"error": "bad token (the phone's update-token differs from this server's)"})
            return False
        if abs(time.time() - int(t)) > SKEW:
            self.reply(401, {"error": "clock differs by more than %d s" % SKEW, "serverTime": int(time.time())})
            return False
        return True

    def do_GET(self):
        path = self.path.split("?")[0]
        if path not in ("/manifest.json", "/aaa-daemon.jar", "/config.json"):
            return self.reply(404, {"error": "not found"})
        if not self.authorized(path):
            return
        c = self.cfg
        jar = c["jar"]
        if not os.path.isfile(jar):
            return self.reply(503, {"error": "no jar at %s; build it first" % jar})
        version = c["version"] or open(os.path.join(os.path.dirname(jar), "version.txt")).read().strip()
        if path == "/manifest.json":
            token = load_token(c["token_file"], False)
            return self.reply(200, build_manifest(token, jar, version, c["config"]))
        if path == "/config.json":
            if not c["config"]:
                return self.reply(404, {"error": "this server has no --config"})
            return self.reply(200, open(c["config"], "rb").read(), "application/json")
        return self.reply(200, open(jar, "rb").read(), "application/java-archive")


class Server(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def main():
    here = os.path.dirname(os.path.abspath(__file__))
    root = os.path.dirname(here)
    p = argparse.ArgumentParser()
    p.add_argument("--port", type=int, default=8800)
    p.add_argument("--bind", default="0.0.0.0")
    p.add_argument("--jar", default=os.path.join(root, "build", "aaa-daemon.jar"))
    p.add_argument("--version", default=None, help="default: build/version.txt next to the jar")
    p.add_argument("--config", default=None, help="also offer this config.json (it must hold the phone's updateUrl)")
    p.add_argument("--token-file", default=os.path.join(root, ".update-token"))
    p.add_argument("--print-manifest", action="store_true", help="print the manifest and exit")
    a = p.parse_args()
    token = load_token(a.token_file, True)
    if a.version is None and not os.path.isfile(os.path.join(os.path.dirname(a.jar), "version.txt")):
        sys.exit("no version: build with build.sh or pass --version")
    Handler.cfg = {"jar": a.jar, "version": a.version, "config": a.config, "token_file": a.token_file}
    if a.print_manifest:
        version = a.version or open(os.path.join(os.path.dirname(a.jar), "version.txt")).read().strip()
        print(json.dumps(build_manifest(token, a.jar, version, a.config), indent=2))
        return
    srv = Server((a.bind, a.port), Handler)
    print("serving %s (version %s)%s on %s:%d" % (a.jar, a.version or "from version.txt", " + config" if a.config else "", a.bind, a.port), file=sys.stderr)
    print("token fingerprint %s (the phone prints the same after --push-update-token)" % fingerprint(token), file=sys.stderr)
    sys.stderr.flush()
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
