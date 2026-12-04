#!/usr/bin/env python3
"""Mock Live Notes companion server (docs/companion-api.md) for trying the Android app.

    python3 tools/mock_server.py --port 8790 --token test-token --notes /tmp/mock-notes

Then pair the emulator with
    adb shell am start -a android.intent.action.VIEW \
        -d 'livenotes://pair?url=http%3A%2F%2F10.0.2.2%3A8790&token=test-token'
(debug builds allow plain HTTP; real servers are https via `tailscale serve`).

Behaviour: items are `pending` for --processing-seconds and then `done` with a new note in the
notes folder. `POST /admin/forget?id=…` makes the server forget an item (the app must re-upload
after the 404), `POST /admin/fail?id=…` turns it into `error`. Standard library only.
"""
import argparse
import datetime as dt
import json
import mimetypes
import os
import re
import struct
import threading
import time
import zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

ID_RE = re.compile(r"^[A-Za-z0-9-]{8,64}$")
IMAGE_TYPES = {".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".bmp"}
MAX_AUDIO = 1 << 30


def png(width, height, color):
    """A solid-colour PNG, enough to see that images load."""
    raw = b"".join(b"\x00" + bytes(color) * width for _ in range(height))

    def chunk(kind, data):
        c = kind + data
        return struct.pack(">I", len(data)) + c + struct.pack(">I", zlib.crc32(c) & 0xFFFFFFFF)

    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(raw)) + chunk(b"IEND", b"")


class State:
    def __init__(self, notes: Path, processing_seconds: float):
        self.notes = notes
        self.processing = processing_seconds
        self.items = {}  # id -> dict(status, created, kind, …)
        self.lock = threading.Lock()
        self.uploads = notes.parent / (notes.name + "-uploads")
        self.uploads.mkdir(parents=True, exist_ok=True)

    def status(self, item_id):
        item = self.items[item_id]
        if item["status"] == "pending" and time.time() - item["created"] >= self.processing:
            self.finish(item_id, item)
        out = {"id": item_id, "status": item["status"]}
        if item["status"] == "pending":
            elapsed = time.time() - item["created"]
            out["stage"] = "transcribing" if item["kind"] == "audio" else "fetching"
            out["progress"] = round(min(elapsed / max(self.processing, 0.1), 0.99), 2)
        elif item["status"] == "done":
            out["path"], out["title"] = item["path"], item["title"]
        else:
            out["error"] = item["error"]
        return out

    def finish(self, item_id, item):
        now = dt.datetime.now().astimezone()
        if item["kind"] == "audio":
            title = "Aufnahme vom Handy"
            created = item.get("recorded_at") or now.isoformat(timespec="seconds")
            body = (
                f"<!-- ln:summary -->\n## Zusammenfassung\n- Testaufnahme, {item['size']} Byte empfangen\n\n"
                "<!-- ln:transcript -->\n## Transkript\n[00:00:01] Ich (de): Hallo, das ist ein Test.\n"
                "[00:00:04] Ich (de): Zweite Zeile.\n"
            )
        else:
            title = item.get("title") or item.get("url") or (item.get("text") or "Geteilt").splitlines()[0]
            created = now.isoformat(timespec="seconds")
            body = f"[{item.get('url') or ''}]({item.get('url') or ''})\n\n{item.get('text') or ''}\n"
        folder = self.notes / now.strftime("%Y/%m")
        folder.mkdir(parents=True, exist_ok=True)
        safe = re.sub(r"[^\w .-]", "", title)[:60].strip() or "Notiz"
        path = folder / f"{now.strftime('%Y-%m-%d %H%M%S')} {safe}.md"
        path.write_text(f"---\ntitle: {title}\ncreated: {created}\n---\n\n# {title}\n\n{body}", encoding="utf-8")
        item.update(status="done", path=str(path.relative_to(self.notes)), title=title)


def seed(notes: Path):
    if any(notes.rglob("*.md")):
        return
    folder = notes / "2026" / "12"
    (folder / "assets").mkdir(parents=True, exist_ok=True)
    (folder / "assets" / "0123456789ab.png").write_bytes(png(320, 180, (0x2F, 0x5D, 0xA8)))
    (folder / "2026-12-03 0930 Teamrunde Budget.md").write_text(
        "---\nid: 01JB8Z4K7Q2W3E4R5T6Y7U8I9O\ntitle: Teamrunde Budget\ncreated: 2026-12-03T09:30:12+01:00\n"
        "duration: 00:41:07\nlanguages:\n- de\n---\n\n# Teamrunde Budget\n\n"
        "<!-- ln:summary -->\n## Zusammenfassung\n- Das Budget für Q1 wird nächste Woche final besprochen\n"
        "- Frau Li schickt das aktualisierte Angebot bis Freitag\n\n"
        "<!-- ln:notes -->\n## Meine Notizen\n- Budget Q1 klären\n\n![Whiteboard](assets/0123456789ab.png)\n\n"
        "<!-- ln:transcript -->\n## Transkript\n[00:00:03] Ich (de): Können wir das Budget bis Freitag festzurren?\n"
        "[00:00:11] Frau Li (zh): 我们下周再讨论预算。\n[00:00:19] Ich (de): Gut, dann machen wir das so.\n",
        encoding="utf-8",
    )
    (folder / "2026-12-02 1400 Angebot Li.md").write_text(
        "---\ntitle: Angebot Li\ncreated: 2026-12-02T14:00:00+01:00\n---\n\n# Angebot Li\n\n"
        "Preis gilt bis Ende Q1. Siehe [Teamrunde](2026-12-03%200930%20Teamrunde%20Budget.md).\n",
        encoding="utf-8",
    )


def note_meta(notes: Path, path: Path):
    text = path.read_text(encoding="utf-8", errors="replace")
    m = re.match(r"^---\n(.*?)\n---", text, re.S)
    fm = dict(re.findall(r"^(\w+):\s*(.*)$", m.group(1), re.M)) if m else {}
    created = fm.get("created") or dt.datetime.fromtimestamp(path.stat().st_mtime).astimezone().isoformat(timespec="seconds")
    return {"path": str(path.relative_to(notes)), "title": fm.get("title") or path.stem, "created": created}, text


def make_handler(state: State, token: str):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):
            print(f"{self.command} {self.path} -> {args[1] if len(args) > 1 else ''}", flush=True)

        def send_json(self, code, obj):
            data = json.dumps(obj, ensure_ascii=False).encode()
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def error(self, code, msg):
            self.send_json(code, {"error": msg})

        def authorized(self):
            if self.headers.get("Authorization") != f"Bearer {token}":
                self.drain()
                self.error(401, "invalid token")
                return False
            return True

        def drain(self):
            n = int(self.headers.get("Content-Length") or 0)
            while n > 0:
                n -= len(self.rfile.read(min(n, 1 << 16)) or b"x" * n)

        def safe_path(self, rel):
            if not rel or rel.startswith("/") or ".." in rel.split("/"):
                return None
            p = (state.notes / rel).resolve()
            return p if str(p).startswith(str(state.notes.resolve()) + os.sep) else None

        def do_GET(self):
            if not self.authorized():
                return
            u = urlparse(self.path)
            q = {k: v[0] for k, v in parse_qs(u.query).items()}
            if u.path == "/v1/ping":
                return self.send_json(200, {"app": "live-notes", "version": "mock", "api": 2})
            if u.path.startswith("/v1/items/"):
                item_id = u.path.rsplit("/", 1)[1]
                with state.lock:
                    if item_id not in state.items:
                        return self.error(404, "unknown item")
                    return self.send_json(200, state.status(item_id))
            if u.path == "/v1/notes":
                limit = max(1, min(200, int(q.get("limit", 50))))
                needle = q.get("q", "").strip().lower()
                out = []
                for p in state.notes.rglob("*.md"):
                    meta, text = note_meta(state.notes, p)
                    if needle:
                        i = text.lower().find(needle)
                        if i < 0:
                            continue
                        meta["snippet"] = text[max(0, i - 40): i + 80].replace("\n", " ")
                    out.append(meta)
                out.sort(key=lambda n: n["created"], reverse=True)
                return self.send_json(200, {"notes": out[:limit]})
            if u.path == "/v1/note":
                p = self.safe_path(q.get("path", ""))
                if p is None or p.suffix != ".md":
                    return self.error(400, "invalid path")
                if not p.exists():
                    return self.error(404, "not found")
                meta, text = note_meta(state.notes, p)
                return self.send_json(200, {**meta, "content": text})
            if u.path == "/v1/file":
                p = self.safe_path(q.get("path", ""))
                if p is None or p.suffix.lower() not in IMAGE_TYPES:
                    return self.error(400, "invalid path")
                if not p.exists():
                    return self.error(404, "not found")
                data = p.read_bytes()
                self.send_response(200)
                self.send_header("Content-Type", mimetypes.guess_type(p.name)[0] or "application/octet-stream")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
                return
            self.error(404, "not found")

        def do_POST(self):
            if not self.authorized():
                return
            u = urlparse(self.path)
            q = {k: v[0] for k, v in parse_qs(u.query).items()}
            n = int(self.headers.get("Content-Length") or 0)
            if u.path == "/v1/audio":
                item_id = q.get("id", "")
                if not ID_RE.match(item_id) or not q.get("recorded_at"):
                    self.drain()
                    return self.error(400, "id oder recorded_at fehlt")
                if n > MAX_AUDIO:
                    self.drain()
                    return self.error(413, "Datei zu groß")
                with state.lock:
                    known = state.items.get(item_id)
                    if known and known["status"] in ("pending", "done"):
                        self.drain()
                        return self.send_json(200, state.status(item_id))
                target = state.uploads / f"{item_id}.ogg"
                with open(target, "wb") as f:
                    left = n
                    while left > 0:
                        chunk = self.rfile.read(min(left, 1 << 16))
                        if not chunk:
                            break
                        f.write(chunk)
                        left -= len(chunk)
                with state.lock:
                    state.items[item_id] = {"status": "pending", "created": time.time(), "kind": "audio",
                                            "recorded_at": q["recorded_at"], "size": n}
                    return self.send_json(202, state.status(item_id))
            if u.path == "/v1/share":
                try:
                    body = json.loads(self.rfile.read(n) or b"{}")
                except ValueError:
                    return self.error(400, "ungültiges JSON")
                item_id = str(body.get("id", ""))
                if not ID_RE.match(item_id) or not (body.get("url") or body.get("text")):
                    return self.error(400, "Ungültige Anfrage.")
                with state.lock:
                    known = state.items.get(item_id)
                    if known and known["status"] in ("pending", "done"):
                        return self.send_json(200, state.status(item_id))
                    state.items[item_id] = {"status": "pending", "created": time.time(), "kind": "share",
                                            "url": body.get("url"), "text": body.get("text"), "title": body.get("title")}
                    return self.send_json(202, state.status(item_id))
            if u.path in ("/admin/forget", "/admin/fail"):
                self.drain()
                with state.lock:
                    item_id = q.get("id", "")
                    if u.path == "/admin/forget":
                        state.items.pop(item_id, None)
                    elif item_id in state.items:
                        state.items[item_id].update(status="error", error=q.get("msg", "Keine Sprache erkannt."))
                return self.send_json(200, {"ok": True})
            self.drain()
            self.error(404, "not found")

    return Handler


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--port", type=int, default=8790)
    ap.add_argument("--host", default="127.0.0.1")  # the emulator reaches it as 10.0.2.2
    ap.add_argument("--token", default="test-token")
    ap.add_argument("--notes", default="/tmp/live-notes-mock/notes")
    ap.add_argument("--processing-seconds", type=float, default=8)
    args = ap.parse_args()
    notes = Path(args.notes)
    notes.mkdir(parents=True, exist_ok=True)
    seed(notes)
    state = State(notes, args.processing_seconds)
    server = ThreadingHTTPServer((args.host, args.port), make_handler(state, args.token))
    print(f"mock Live Notes on {args.host}:{args.port}, notes in {notes}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
