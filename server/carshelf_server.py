#!/usr/bin/env python3
"""
CarShelf home server - shares a music folder with the CarShelf app in your car.

Usage:
    python3 carshelf_server.py /path/to/Music --token SOMESECRET [--port 8642]

Only needs the Python 3.8+ standard library. Run it on any computer that is on
the same Wi-Fi the car joins (or that the car can reach over your phone's hotspot).

Endpoints (all require ?token=... or header "X-CarShelf-Token" when --token is set):
    GET /manifest.json      list of audio files + cover images, with size and mtime
    GET /files/<rel path>   the file itself; supports HTTP Range so downloads resume
    GET /ping               "ok" - used by the app's "Test connection" button
"""
import argparse
import hmac
import json
import mimetypes
import os
import socket
import sys
import time
import urllib.parse
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

AUDIO_EXT = {".mp3", ".m4a", ".aac", ".flac", ".ogg", ".oga", ".opus", ".wav", ".mka", ".wma"}
ART_NAMES = {"cover", "folder", "front", "album", "albumart", "albumartsmall"}
ART_EXT = {".jpg", ".jpeg", ".png", ".webp"}
CHUNK = 256 * 1024
MANIFEST_CACHE_SECONDS = 30


def scan(root):
    """Walk the music folder and return the manifest dict."""
    tracks, art = [], []
    root = os.path.realpath(root)
    for dirpath, dirnames, filenames in os.walk(root, followlinks=False):
        dirnames[:] = sorted(d for d in dirnames if not d.startswith("."))
        for name in sorted(filenames):
            if name.startswith("."):
                continue
            stem, ext = os.path.splitext(name)
            ext = ext.lower()
            full = os.path.join(dirpath, name)
            try:
                st = os.stat(full)
            except OSError:
                continue
            rel = os.path.relpath(full, root).replace(os.sep, "/")
            entry = {"path": rel, "size": st.st_size, "mtime": int(st.st_mtime)}
            if ext in AUDIO_EXT:
                tracks.append(entry)
            elif ext in ART_EXT and stem.lower() in ART_NAMES:
                art.append(entry)
    total = sum(t["size"] for t in tracks)
    return {"version": 1, "generated": int(time.time()), "totalBytes": total,
            "tracks": tracks, "art": art}


class Handler(BaseHTTPRequestHandler):
    server_version = "CarShelf/1.0"
    root = "."
    token = None
    _manifest = None
    _manifest_time = 0.0

    # ---- helpers -------------------------------------------------------
    def log_message(self, fmt, *args):
        sys.stderr.write("%s  %s\n" % (self.log_date_time_string(), fmt % args))

    def _authorised(self, query):
        if not self.token:
            return True
        supplied = self.headers.get("X-CarShelf-Token") or query.get("token", [""])[0]
        return hmac.compare_digest(supplied.encode(), self.token.encode())

    def _send_text(self, status, text, ctype="text/plain; charset=utf-8"):
        body = text.encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def _manifest_json(self):
        cls = type(self)
        now = time.time()
        if cls._manifest is None or now - cls._manifest_time > MANIFEST_CACHE_SECONDS:
            cls._manifest = json.dumps(scan(cls.root), ensure_ascii=False)
            cls._manifest_time = now
        return cls._manifest

    def _resolve(self, rel):
        """Map a URL path to a real file inside root, refusing anything outside it."""
        root = os.path.realpath(self.root)
        target = os.path.realpath(os.path.join(root, rel))
        if target != root and not target.startswith(root + os.sep):
            return None
        return target if os.path.isfile(target) else None

    # ---- request handling ----------------------------------------------
    def do_HEAD(self):
        self.do_GET()

    def do_GET(self):
        parsed = urllib.parse.urlsplit(self.path)
        query = urllib.parse.parse_qs(parsed.query)
        if not self._authorised(query):
            self._send_text(HTTPStatus.UNAUTHORIZED, "bad or missing token\n")
            return
        path = urllib.parse.unquote(parsed.path)
        if path == "/ping":
            self._send_text(HTTPStatus.OK, "ok\n")
        elif path == "/manifest.json":
            self._send_text(HTTPStatus.OK, self._manifest_json(), "application/json; charset=utf-8")
        elif path.startswith("/files/"):
            self._send_file(path[len("/files/"):])
        else:
            self._send_text(HTTPStatus.NOT_FOUND, "not found\n")

    def _send_file(self, rel):
        full = self._resolve(rel)
        if full is None:
            self._send_text(HTTPStatus.NOT_FOUND, "not found\n")
            return
        size = os.path.getsize(full)
        start, end = 0, size - 1
        status = HTTPStatus.OK
        rng = self.headers.get("Range")
        if rng and rng.startswith("bytes="):
            try:
                a, _, b = rng[6:].split(",")[0].strip().partition("-")
                if a:
                    start = int(a)
                    end = int(b) if b else size - 1
                else:  # suffix range: last N bytes
                    start = max(0, size - int(b))
                end = min(end, size - 1)
                if start > end or start >= size:
                    self.send_response(HTTPStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                    self.send_header("Content-Range", "bytes */%d" % size)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                status = HTTPStatus.PARTIAL_CONTENT
            except ValueError:
                start, end = 0, size - 1
        length = end - start + 1
        ctype = mimetypes.guess_type(full)[0] or "application/octet-stream"
        self.send_response(status)
        self.send_header("Content-Type", ctype)
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(length))
        if status == HTTPStatus.PARTIAL_CONTENT:
            self.send_header("Content-Range", "bytes %d-%d/%d" % (start, end, size))
        self.end_headers()
        if self.command == "HEAD":
            return
        try:
            with open(full, "rb") as f:
                f.seek(start)
                remaining = length
                while remaining > 0:
                    buf = f.read(min(CHUNK, remaining))
                    if not buf:
                        break
                    self.wfile.write(buf)
                    remaining -= len(buf)
        except (BrokenPipeError, ConnectionResetError):
            pass  # car drove away mid-download; it will resume next time


def local_ips():
    ips = set()
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("10.255.255.255", 1))
        ips.add(s.getsockname()[0])
        s.close()
    except OSError:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ips.add(info[4][0])
    except OSError:
        pass
    return sorted(ip for ip in ips if not ip.startswith("127."))


def main():
    ap = argparse.ArgumentParser(description="Share a music folder with the CarShelf car app.")
    ap.add_argument("music_dir")
    ap.add_argument("--port", type=int, default=8642)
    ap.add_argument("--token", help="shared secret; enter the same value in the car app")
    ap.add_argument("--bind", default="0.0.0.0")
    args = ap.parse_args()

    if not os.path.isdir(args.music_dir):
        sys.exit("Not a folder: %s" % args.music_dir)
    if not args.token:
        print("WARNING: no --token given; anyone on your network can read this folder.")

    Handler.root = os.path.realpath(args.music_dir)
    Handler.token = args.token
    m = scan(Handler.root)
    print("Sharing %d tracks (%.1f GB) from %s" % (len(m["tracks"]), m["totalBytes"] / 1e9, Handler.root))
    print("In the car app, set the server address to one of:")
    for ip in local_ips() or ["<this-computer's-IP>"]:
        print("    http://%s:%d" % (ip, args.port))
    print("Press Ctrl+C to stop.")
    httpd = ThreadingHTTPServer((args.bind, args.port), Handler)
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        print("\nStopped.")


if __name__ == "__main__":
    main()
