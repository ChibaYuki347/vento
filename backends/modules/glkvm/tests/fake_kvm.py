# SPDX-FileCopyrightText: 2026 The Vento Titan contributors
# SPDX-License-Identifier: GPL-3.0-or-later
"""A stand-in for a GL.iNet KVM: kvmd's login, input and picture sockets as
gl-inet/glkvm has them, with three computers and one that is asleep. Prints its port, then a line for
each thing it is sent."""

import base64
import hashlib
import json
import os
import ssl
import struct
import subprocess
import sys
import tempfile
import threading
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PASSWORD = "p&ss w+rd"
TOKEN = "0f" * 32
SIZES = {
    0: "6742c028d900780227e5c044000003000400000300283c60c920",  # 1920x1080
    1: "67640032acd9402800b5b0110000030001000003000a0f183196",  # 2560x1440
    2: "674d4020eca02b030f3780880000030008000003005078c18cb0",  # 1366x768
}

lock = threading.Lock()
active = 0
control = None


def say(line):
    with lock:
        print(line, flush=True)


class Kvm(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def answer(self, status, result):
        body = json.dumps({"ok": status == 200, "result": result}).encode()
        self.send_response(status)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def allowed(self):
        return self.headers.get("Cookie") == f"auth_token={TOKEN}"

    def do_POST(self):
        global active
        form = urllib.parse.parse_qs(self.rfile.read(int(self.headers["Content-Length"])).decode())
        url = urllib.parse.urlparse(self.path)
        if url.path == "/api/auth/login":
            right = form["user"] == ["admin"] and form["passwd"] == [PASSWORD]
            say(f"login {'right' if right else 'wrong'}")
            self.answer(*((200, {"token": TOKEN}) if right else (403, {"error": "ForbiddenError"})))
        elif url.path == "/api/switch/set_active" and self.allowed():
            active = int(urllib.parse.parse_qs(url.query)["port"][0])
            say(f"port {active}")
            self.answer(200, {})
            control.event("switch", {"summary": {"active_port": active}})
        else:
            self.answer(404, {})

    def do_GET(self):
        global control
        if not self.allowed():
            return self.answer(401, {})
        accept = hashlib.sha1((self.headers["Sec-WebSocket-Key"] + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode())
        self.send_response(101)
        self.send_header("Upgrade", "websocket")
        self.send_header("Connection", "Upgrade")
        self.send_header("Sec-WebSocket-Accept", base64.b64encode(accept.digest()).decode())
        self.end_headers()
        self.close_connection = True
        if self.path == "/api/ws?stream=1":
            control = self
            self.event("hid", {"mouse": {"absolute": True}})
            ports = [{"name": n} for n in ("desk-pc", "mac-studio", "work-pc", "asleep")]
            self.event("switch", {"model": {"ports": ports}, "summary": {"active_port": active},
                                  "video": {"links": [True, True, True, False]}})
            self.frame(9, b"there?")
            self.serve(self.input)
        elif self.path == "/api/media/ws":
            self.event("media", {"video": {"h264": {"profile_level_id": "42E01F"}}})
            self.serve(self.media)

    def frame(self, op, payload, last=True):
        n = len(payload)
        head = bytes([(0x80 if last else 0) | op])
        head += bytes([n]) if n < 126 else b"\x7e" + struct.pack(">H", n)
        self.wfile.write(head + payload)

    def event(self, kind, event):
        self.frame(1, json.dumps({"event_type": kind, "event": event}).encode())

    def serve(self, handle):
        while True:
            head = self.rfile.read(2)
            if len(head) < 2:
                return
            assert head[1] & 0x80, "a client has to mask"
            n = head[1] & 0x7F
            if n == 126:
                n = struct.unpack(">H", self.rfile.read(2))[0]
            mask = self.rfile.read(4)
            handle(head[0] & 0x0F, bytes(b ^ mask[i % 4] for i, b in enumerate(self.rfile.read(n))))

    def input(self, op, data):
        if op == 10:
            say(f"pong {data.decode()}")
        elif data[0] in (1, 2):
            say(f"{'key' if data[0] == 1 else 'button'} {data[2:].decode()} {'down' if data[1] else 'up'}")
        elif data[0] == 3:
            say("move %d %d" % struct.unpack(">hh", data[1:]))
        elif data[0] == 5:
            say("wheel %d %d" % struct.unpack(">bb", data[2:]))

    def media(self, op, data):
        if op == 1 and json.loads(data) == {"event_type": "start", "event": {"type": "video", "format": "h264"}}:
            say("start")
        elif data != b"\x01":
            return
        if active not in SIZES:
            return
        key = b"\x01\x01\0\0\0\1" + bytes.fromhex(SIZES[active]) + b"\0\0\0\1\x65" + bytes(500)
        # In two pieces, as a server may.
        self.frame(2, key[:100], last=False)
        self.frame(0, key[100:])
        self.frame(2, b"\x01\x00\0\0\0\1\x41" + bytes(50))


with tempfile.TemporaryDirectory() as tmp:
    pem = os.path.join(tmp, "kvm.pem")
    subprocess.run(
        ["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=localhost", "-days", "1",
         "-keyout", pem, "-out", pem + ".crt"],
        check=True, stderr=subprocess.DEVNULL,
    )
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain(pem + ".crt", pem)
server = ThreadingHTTPServer(("127.0.0.1", 0), Kvm)
server.daemon_threads = True
server.socket = tls.wrap_socket(server.socket, server_side=True)
say(server.server_port)
threading.Thread(target=server.serve_forever, daemon=True).start()
sys.stdin.read()  # until the test is over
