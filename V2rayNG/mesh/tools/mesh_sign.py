#!/usr/bin/env python3
"""Server-side signing for mesh config bundles. Needs only Python 3 and the openssl command.

The private key is the most valuable thing in the mesh: whoever holds it can push configs to every
phone. Keep it offline (a machine that never serves anything), sign there, and copy only the
signed bundle to the web server.

  keygen  --key KEY.pem                    create a P-256 key (refuses to overwrite)
  pubkey  --key KEY.pem                    print the public key to pin in the app, and its key id
  sign    --key KEY.pem --links FILE       sign share links, one per line
          [--opaque FILE]                  ...or sign opaque bytes (e.g. an encrypted config blob)
          [--valid-days N]                 validity, default 7, at most 30
          [--created-at UNIX]              fixed date (tests only)
          --out BUNDLE.b64                 base64 bundle to publish at the update URL
  inspect --bundle BUNDLE.b64              print a bundle's header (does not verify)

Format: see SignedBundle.kt. The signature covers DOMAIN + every byte before the signature length.
"""
import argparse
import base64
import hashlib
import os
import struct
import subprocess
import sys
import tempfile
import time

DOMAIN = b"mahsang-mesh-signed-bundle-v1"
FORMAT_VERSION = 1
CONTENT_LINKS = 1
CONTENT_OPAQUE = 2
MAX_VALIDITY_DAYS = 30
MAX_CONTENT = 16 * 1024 - 64  # stays under the mesh packet limit with header and signature
SCHEMES = ("vmess://", "vless://", "ss://", "trojan://", "socks://", "hysteria2://", "hy2://", "wireguard://")


def openssl(*args, data=None):
    r = subprocess.run(["openssl", *args], input=data, capture_output=True)
    if r.returncode != 0:
        sys.exit("openssl failed: " + r.stderr.decode(errors="replace").strip())
    return r.stdout


def public_der(key_path):
    return openssl("pkey", "-in", key_path, "-pubout", "-outform", "DER")


def key_id(der):
    return struct.unpack(">q", hashlib.sha256(der).digest()[:8])[0]


def cmd_keygen(a):
    if os.path.exists(a.key):
        sys.exit(f"{a.key} exists; refusing to overwrite a key")
    pem = openssl("genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:P-256",
                  "-pkeyopt", "ec_param_enc:named_curve")
    fd = os.open(a.key, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "wb") as f:
        f.write(pem)
    print(f"wrote {a.key} (mode 600). Back it up offline.")
    cmd_pubkey(a)


def cmd_pubkey(a):
    der = public_der(a.key)
    print("public key (base64 DER, pin this in the app):")
    print(base64.b64encode(der).decode())
    print(f"key id: {key_id(der) & 0xffffffffffffffff:#018x}")


def read_links(path):
    with open(path, encoding="utf-8") as f:
        links = [l.strip() for l in f if l.strip()]
    if not links:
        sys.exit("no links")
    for l in links:
        if not l.lower().startswith(SCHEMES):
            sys.exit(f"unsupported link: {l[:40]}...")
    return "\n".join(links).encode("utf-8")


def cmd_sign(a):
    if bool(a.links) == bool(a.opaque):
        sys.exit("give exactly one of --links or --opaque")
    if not 1 <= a.valid_days <= MAX_VALIDITY_DAYS:
        sys.exit(f"--valid-days must be 1..{MAX_VALIDITY_DAYS}")
    if a.links:
        ctype, content = CONTENT_LINKS, read_links(a.links)
    else:
        ctype = CONTENT_OPAQUE
        with open(a.opaque, "rb") as f:
            content = f.read()
    if len(content) > MAX_CONTENT:
        sys.exit(f"content is {len(content)} bytes; the limit is {MAX_CONTENT}")

    created = int(a.created_at) if a.created_at else int(time.time())
    valid_until = created + a.valid_days * 86400
    der = public_der(a.key)
    signed = struct.pack(">BqqqBI", FORMAT_VERSION, key_id(der), created, valid_until, ctype, len(content)) + content

    with tempfile.NamedTemporaryFile(delete=False) as t:
        t.write(DOMAIN + signed)
        msg_path = t.name
    sig = openssl("dgst", "-sha256", "-sign", a.key, msg_path)

    # Verify with the public key before publishing anything.
    with tempfile.NamedTemporaryFile(delete=False) as s, tempfile.NamedTemporaryFile(delete=False) as p:
        s.write(sig)
        p.write(openssl("pkey", "-in", a.key, "-pubout"))
        sig_path, pub_path = s.name, p.name
    try:
        openssl("dgst", "-sha256", "-verify", pub_path, "-signature", sig_path, msg_path)
    finally:
        for path in (msg_path, sig_path, pub_path):
            os.unlink(path)

    bundle = signed + struct.pack(">H", len(sig)) + sig
    with open(a.out, "w") as f:
        f.write(base64.b64encode(bundle).decode() + "\n")
    print(f"signed {len(content)} bytes, valid until {time.strftime('%Y-%m-%d %H:%M UTC', time.gmtime(valid_until))}")
    print(f"wrote {a.out}")


def cmd_inspect(a):
    with open(a.bundle) as f:
        b = base64.b64decode(f.read().strip())
    v, kid, created, until, ctype, n = struct.unpack(">BqqqBI", b[:30])
    print(f"version {v}, key id {kid & 0xffffffffffffffff:#018x}, content type {ctype}, {n} bytes")
    print(f"created {time.strftime('%Y-%m-%d %H:%M UTC', time.gmtime(created))}, "
          f"valid until {time.strftime('%Y-%m-%d %H:%M UTC', time.gmtime(until))}")
    if ctype == CONTENT_LINKS:
        print(f"{len(b[30:30 + n].decode().splitlines())} links")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    k = sub.add_parser("keygen"); k.add_argument("--key", required=True); k.set_defaults(f=cmd_keygen)
    p = sub.add_parser("pubkey"); p.add_argument("--key", required=True); p.set_defaults(f=cmd_pubkey)
    s = sub.add_parser("sign")
    s.add_argument("--key", required=True)
    s.add_argument("--links")
    s.add_argument("--opaque")
    s.add_argument("--valid-days", type=int, default=7)
    s.add_argument("--created-at")
    s.add_argument("--out", required=True)
    s.set_defaults(f=cmd_sign)
    i = sub.add_parser("inspect"); i.add_argument("--bundle", required=True); i.set_defaults(f=cmd_inspect)
    a = ap.parse_args()
    a.f(a)


if __name__ == "__main__":
    main()
