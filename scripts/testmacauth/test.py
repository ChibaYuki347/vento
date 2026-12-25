#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 ChibaYuki347
# SPDX-License-Identifier: GPL-3.0-or-later
"""Log in with vento_libvnc_probe to a stand-in for macOS Screen Sharing.

    scripts/testmacauth/test.py build/host/backends/modules/libvnc/cpp/vento_libvnc_probe

The stand-in offers the security types macOS does and implements type 30
(Apple Remote Desktop: Diffie-Hellman, MD5, AES-128-ECB) with Python's own
integers and the openssl command, sharing no code with the client, then
serves a 16x16 desktop. Standard library only.
"""
import hashlib
import secrets
import socket
import struct
import subprocess
import sys
import threading

# What a current Mac mini was seen to offer (December 2026), in its order.
TYPES = bytes([6, 30, 33, 36, 31, 32, 35])
# RFC 2409's second Oakley group: 1024 bits, the size macOS uses.
PRIME = int(
    "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74"
    "020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F1437"
    "4FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED"
    "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE65381FFFFFFFFFFFFFFFF", 16)
KEYLEN = 128
GEN = 2


def recv(c, n):
    b = b""
    while len(b) < n:
        d = c.recv(n - len(b))
        if not d:
            raise EOFError(f"closed after {len(b)} of {n} bytes")
        b += d
    return b


def cstr(b):
    return b.split(b"\0", 1)[0].decode()


def serve(listener, prime, accept, seen):
    c, _ = listener.accept()
    with c:
        c.settimeout(20)
        try:
            c.sendall(b"RFB 003.889\n")
            seen["version"] = recv(c, 12)
            c.sendall(bytes([len(TYPES)]) + TYPES)
            seen["type"] = recv(c, 1)[0]
            priv = secrets.randbelow(PRIME - 4) + 2
            c.sendall(struct.pack(">HH", GEN, KEYLEN) + prime.to_bytes(KEYLEN, "big")
                      + pow(GEN, priv, PRIME).to_bytes(KEYLEN, "big"))
            ciphertext, pub = recv(c, 128), recv(c, KEYLEN)
            shared = pow(int.from_bytes(pub, "big"), priv, PRIME).to_bytes(KEYLEN, "big")
            plain = subprocess.run(
                ["openssl", "enc", "-d", "-aes-128-ecb", "-nopad", "-K", hashlib.md5(shared).hexdigest()],
                input=ciphertext, stdout=subprocess.PIPE, check=True).stdout
            seen["user"], seen["password"] = cstr(plain[:64]), cstr(plain[64:])
            seen["pub"] = pub
            if (seen["user"], seen["password"]) != accept:
                reason = b"Authentication failed"
                c.sendall(struct.pack(">II", 1, len(reason)) + reason)
                return
            c.sendall(struct.pack(">I", 0))
            recv(c, 1)  # ClientInit
            c.sendall(struct.pack(">HH", 16, 16)
                      + struct.pack(">BBBBHHHBBBxxx", 32, 24, 0, 1, 255, 255, 255, 16, 8, 0)
                      + struct.pack(">I", 4) + b"fake")
            seen["session"] = True
            c.settimeout(3)
            while c.recv(4096):
                pass
        except (EOFError, OSError) as e:
            seen["end"] = repr(e)


def run(probe, user, password, accept, prime=PRIME):
    seen = {}
    with socket.create_server(("127.0.0.1", 0)) as listener:
        listener.settimeout(20)
        t = threading.Thread(target=serve, args=(listener, prime, accept, seen), daemon=True)
        t.start()
        p = subprocess.run(
            [probe, f"127.0.0.1::{listener.getsockname()[1]}", "--user", user, "--password", password,
             "--seconds", "1", "--connect-timeout", "15"],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=40, text=True, errors="replace")
        t.join(10)
    return seen, p


def main():
    probe = sys.argv[1]
    failed = 0

    def check(name, ok, seen, p):
        nonlocal failed
        print("ok  " if ok else "FAIL", name)
        if not ok:
            failed += 1
            print(seen, "exit", p.returncode, p.stdout, sep="\n")

    pubs = set()
    for user, password in [("yuki", "correct horse"), ("千葉", "パスワード"), ("a", "x" * 63)]:
        seen, p = run(probe, user, password, (user, password))
        pubs.add(seen.get("pub"))
        check(f"login, password of {len(password.encode())} bytes",
              seen.get("type") == 30 and seen.get("session") and p.returncode >= 0, seen, p)
    check("a new key pair per login", len(pubs) == 3, pubs, p)

    seen, p = run(probe, "yuki", "wrong", ("yuki", "right"))
    check("wrong password is refused, not a crash",
          seen.get("password") == "wrong" and not seen.get("session") and p.returncode >= 0, seen, p)

    seen, p = run(probe, "yuki", "secret", ("yuki", "secret"), prime=0)
    check("a zero prime is refused before anything is sent",
          "user" not in seen and p.returncode >= 0, seen, p)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
