#!/usr/bin/env python3
import argparse
import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit

from scenarios import NAMES, sessions
from transcript import TranscriptFixture
import attachments_http
import session_http
import transcript_http


class FixtureState:
    def __init__(self):
        self.condition = threading.Condition()
        self.name = "empty"
        self.version = 0
        self.attachments = attachments_http.FixtureAttachmentState()
        self._transcript = None

    def select(self, name):
        if name not in NAMES:
            raise ValueError("unknown scenario")
        with self.condition:
            self.name = name
            if name == "cache":
                if self._transcript is None:
                    self._transcript = TranscriptFixture()
                else:
                    self._transcript.reset()
            self.changed()

    def snapshot(self):
        with self.condition:
            rows = self.transcript.rows() if self.name == "cache" else sessions(self.name)
            return self.version, rows

    @property
    def transcript(self):
        if self._transcript is None:
            self._transcript = TranscriptFixture()
        return self._transcript

    def changed(self):
        self.version += 1
        self.condition.notify_all()


class FixtureServer(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, address):
        self.state = FixtureState()
        super().__init__(address, Handler)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *_args):
        pass

    def respond(self, status, body):
        raw = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self):
        target = urlsplit(self.path)
        path = target.path
        if transcript_http.get(self, path, target.query):
            return
        if attachments_http.get(self, path):
            return
        if session_http.get(self, path):
            return
        if path == "/api/health":
            self.respond(200, {"status": "healthy"})
        elif path == "/api/auth/verify":
            self.respond(200, {"valid": True})
        elif path == "/api/pi/sessions":
            self.respond(200, {"sessions": self.server.state.snapshot()[1]})
        elif path == "/api/pi/sessions/stream":
            self.stream()
        elif path == "/__fixture/scenario":
            self.respond(200, {"scenario": self.server.state.name})
        else:
            self.respond(404, {"error": "fixture_path_not_supported"})

    def do_POST(self):
        path = urlsplit(self.path).path
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if length < 0 or length > self.max_post_length(path):
                raise ValueError("invalid body length")
            raw = self.rfile.read(length)
            if path == "/api/auth/session":
                self.respond(200, {"token": "fixture-only-token", "expires_in": 28800})
            elif path == transcript_http.CONTROL_PATH:
                transcript_http.post(self, path, json.loads(raw))
            elif path == "/__fixture/scenario":
                self.server.state.select(json.loads(raw)["name"])
                self.respond(200, {"scenario": self.server.state.name})
            elif attachments_http.post(self, path, json.loads(raw)):
                pass
            else:
                self.respond(404, {"error": "fixture_path_not_supported"})
        except (ValueError, KeyError, TypeError):
            self.close_connection = True
            self.respond(400, {"error": "invalid_fixture_request"})

    def max_post_length(self, path):
        # An upload body is a whole data URL; everything else stays tiny.
        return 16 * 1024 * 1024 if attachments_http.UPLOAD_PATH.match(path) else 4096

    def do_DELETE(self):
        if not transcript_http.delete(self, urlsplit(self.path).path):
            self.respond(404, {"error": "fixture_path_not_supported"})

    def send_frame(self, event, payload):
        raw = f"event: {event}\ndata: {json.dumps({'type': event, **payload})}\n\n".encode()
        self.wfile.write(f"{len(raw):x}\r\n".encode() + raw + b"\r\n")
        self.wfile.flush()
        return len(raw)

    def start_stream(self):
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Transfer-Encoding", "chunked")
        self.end_headers()

    def heartbeat(self):
        raw = b": fixture heartbeat\n\n"
        self.wfile.write(f"{len(raw):x}\r\n".encode() + raw + b"\r\n")
        self.wfile.flush()

    def stream(self):
        self.start_stream()
        state = self.server.state
        version, rows = state.snapshot()
        try:
            self.send_frame("snapshot", {"sessions": rows})
            known = {(row["session_id"], row["instance_id"]) for row in rows}
            while True:
                with state.condition:
                    changed = state.condition.wait_for(lambda: state.version != version, timeout=2)
                    next_version, rows = state.snapshot()
                if changed:
                    current = {(row["session_id"], row["instance_id"]) for row in rows}
                    for session_id, instance_id in sorted(known - current):
                        self.send_frame("session_removed", {"session_id": session_id, "instance_id": instance_id})
                    known = current
                    for row in rows:
                        self.send_frame("session", row)
                    version = next_version
                else:
                    self.heartbeat()
        except (BrokenPipeError, ConnectionResetError, OSError):
            return


def main():
    parser = argparse.ArgumentParser(description="Loopback-only Android Pi sessions fixture")
    parser.add_argument("--port", type=int, default=3999)
    args = parser.parse_args()
    if not 0 < args.port <= 65535:
        parser.error("port must be between 1 and 65535")
    with FixtureServer(("127.0.0.1", args.port)) as server:
        print(f"Android Pi fixture ready on 127.0.0.1:{server.server_port}", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()
