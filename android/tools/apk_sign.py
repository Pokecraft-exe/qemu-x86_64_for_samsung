#!/usr/bin/env python3
"""
Package, align and sign an APK without any Java tool.

Used by build-apk-termux.sh. On some Android 15+ phones every Java program
run from Termux (OpenJDK's javac, d8, apksigner, ...) aborts inside the
Android runtime, so this does the last steps in plain Python + openssl:

  * copies the entries of the aapt2-linked base APK, adds classes.dex and the
    native libraries,
  * aligns uncompressed entries on 4 bytes (like zipalign),
  * signs with APK Signature Scheme v2 (RSA 2048 / SHA-256), which is all
    Android 9+ needs; the app's minSdk is 29.

Usage:
  apk_sign.py keygen KEY.pem CERT.pem
  apk_sign.py build BASE.apk OUT.apk KEY.pem CERT.pem --dex classes.dex \
              --lib lib/arm64-v8a/libfoo.so=path/to/libfoo.so ...

Local experiment only: not intended for upstream QEMU submission.
"""

import argparse
import hashlib
import io
import os
import struct
import subprocess
import sys
import tempfile
import zipfile

APK_SIG_BLOCK_MAGIC = b"APK Sig Block 42"
V2_BLOCK_ID = 0x7109871A
RSA_PKCS1_SHA256 = 0x0103
CHUNK = 1024 * 1024
ALIGN_EXTRA_ID = 0xD935  # Android's zip alignment extra field
FIXED_DATE = (2020, 1, 1, 0, 0, 0)


def openssl(*args, data=None):
    try:
        r = subprocess.run(["openssl", *args], input=data, stdout=subprocess.PIPE,
                           stderr=subprocess.PIPE, check=True)
    except FileNotFoundError:
        sys.exit("error: 'openssl' not found (Termux: pkg install openssl-tool)")
    except subprocess.CalledProcessError as e:
        sys.exit("error: openssl %s failed:\n%s" % (args[0], e.stderr.decode(errors="replace")))
    return r.stdout


# ---------------------------------------------------------------------------
# Key generation
# ---------------------------------------------------------------------------

def keygen(key, cert):
    os.makedirs(os.path.dirname(os.path.abspath(key)), exist_ok=True)
    openssl("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-sha256",
            "-days", "10000", "-subj", "/CN=Android Debug/O=Android/C=US",
            "-keyout", key, "-out", cert)
    os.chmod(key, 0o600)


# ---------------------------------------------------------------------------
# Zip writing with alignment
# ---------------------------------------------------------------------------

def add_entry(zf, name, data, compress, align=4):
    info = zipfile.ZipInfo(name, FIXED_DATE)
    info.external_attr = 0o644 << 16
    info.create_system = 3
    if compress:
        info.compress_type = zipfile.ZIP_DEFLATED
        info.extra = b""
    else:
        info.compress_type = zipfile.ZIP_STORED
        # Pad the local header's extra field so that the data starts on an
        # `align`-byte boundary (what zipalign does).
        offset = zf.fp.tell()
        header = 30 + len(name.encode("utf-8"))
        base = header + 6  # extra field: id, size, alignment
        pad = (-(offset + base)) % align
        info.extra = struct.pack("<HHH", ALIGN_EXTRA_ID, 2 + pad, align) + b"\0" * pad
    zf.writestr(info, data, compresslevel=9 if compress else None)


def build_unsigned(base_apk, dex, libs):
    out = io.BytesIO()
    with zipfile.ZipFile(base_apk) as src, zipfile.ZipFile(out, "w") as zf:
        for e in src.infolist():
            if e.filename.startswith("META-INF/"):
                continue
            add_entry(zf, e.filename, src.read(e), e.compress_type != zipfile.ZIP_STORED)
        with open(dex, "rb") as f:
            add_entry(zf, "classes.dex", f.read(), True)
        for name, path in libs:
            with open(path, "rb") as f:
                # Deflated: the app uses extractNativeLibs=true.
                add_entry(zf, name, f.read(), True)
    return out.getvalue()


# ---------------------------------------------------------------------------
# APK Signature Scheme v2
# ---------------------------------------------------------------------------

def u32(v):
    return struct.pack("<I", v)


def u64(v):
    return struct.pack("<Q", v)


def lp(b):
    """uint32 little-endian length-prefixed bytes"""
    return u32(len(b)) + b


def find_eocd(apk):
    # No zip comment is written, so the EOCD record is the last 22 bytes;
    # still search backwards to be safe.
    for i in range(len(apk) - 22, max(-1, len(apk) - 22 - 65536), -1):
        if apk[i:i + 4] == b"PK\x05\x06":
            return i
    raise ValueError("EOCD not found")


def chunked_digest(sections):
    digests = []
    for sec in sections:
        for i in range(0, len(sec), CHUNK):
            chunk = sec[i:i + CHUNK]
            digests.append(hashlib.sha256(b"\xa5" + u32(len(chunk)) + chunk).digest())
    return hashlib.sha256(b"\x5a" + u32(len(digests)) + b"".join(digests)).digest()


def sign_v2(apk, key, cert_pem):
    eocd_off = find_eocd(apk)
    cd_size, cd_off = struct.unpack("<II", apk[eocd_off + 12:eocd_off + 20])
    if cd_off + cd_size != eocd_off:
        raise ValueError("unexpected data between central directory and EOCD")
    entries = apk[:cd_off]
    cd = apk[cd_off:eocd_off]
    eocd = apk[eocd_off:]

    digest = chunked_digest([entries, cd, eocd])

    cert_der = openssl("x509", "-in", cert_pem, "-outform", "DER")
    pub_der = openssl("pkey", "-pubin", "-outform", "DER",
                      data=openssl("x509", "-in", cert_pem, "-pubkey", "-noout"))

    digests = lp(u32(RSA_PKCS1_SHA256) + lp(digest))
    certs = lp(cert_der)
    signed_data = lp(digests) + lp(certs) + lp(b"")  # no additional attributes

    with tempfile.NamedTemporaryFile(delete=False) as t:
        t.write(signed_data)
        tmp = t.name
    try:
        signature = openssl("dgst", "-sha256", "-sign", key, tmp)
    finally:
        os.unlink(tmp)

    signatures = lp(u32(RSA_PKCS1_SHA256) + lp(signature))
    signer = lp(signed_data) + lp(signatures) + lp(pub_der)
    v2_value = lp(lp(signer))

    pair = u64(4 + len(v2_value)) + u32(V2_BLOCK_ID) + v2_value
    block_size = len(pair) + 8 + 16  # pairs + trailing size + magic
    block = u64(block_size) + pair + u64(block_size) + APK_SIG_BLOCK_MAGIC

    new_eocd = eocd[:16] + u32(cd_off + len(block)) + eocd[20:]
    return entries + block + cd + new_eocd


# ---------------------------------------------------------------------------

def main():
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    k = sub.add_parser("keygen")
    k.add_argument("key")
    k.add_argument("cert")
    b = sub.add_parser("build")
    b.add_argument("base")
    b.add_argument("out")
    b.add_argument("key")
    b.add_argument("cert")
    b.add_argument("--dex", required=True)
    b.add_argument("--lib", action="append", default=[],
                   help="APK_PATH=LOCAL_FILE, e.g. lib/arm64-v8a/libx.so=./libx.so")
    a = ap.parse_args()

    if a.cmd == "keygen":
        keygen(a.key, a.cert)
        return
    libs = []
    for spec in a.lib:
        name, _, path = spec.partition("=")
        libs.append((name, path))
    unsigned = build_unsigned(a.base, a.dex, libs)
    signed = sign_v2(unsigned, a.key, a.cert)
    tmp = a.out + ".tmp"
    with open(tmp, "wb") as f:
        f.write(signed)
    os.replace(tmp, a.out)


if __name__ == "__main__":
    main()
