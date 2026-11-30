#!/usr/bin/env python3
"""Probe the demo app's authenticated TLS pairing endpoint."""

import argparse
import getpass
import hashlib
import hmac
import json
import re
import socket
import ssl
import sys


PROTOCOL = "ble-proxy-pairing/1"
MAX_RESPONSE = 4096


def sha256_fingerprint(value):
    cleaned = value.replace(":", "").lower()
    if not re.fullmatch(r"[0-9a-f]{64}", cleaned):
        raise argparse.ArgumentTypeError("expected the 64-digit SHA-256 fingerprint shown by the app")
    return cleaned


def exchange(host, port, fingerprint, request):
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    # The out-of-band app fingerprint is the trust anchor for its self-signed certificate.
    context.check_hostname = False
    context.verify_mode = ssl.CERT_NONE
    with socket.create_connection((host, port), timeout=8) as connection:
        with context.wrap_socket(connection, server_hostname=host) as secure:
            certificate = secure.getpeercert(binary_form=True)
            actual = hashlib.sha256(certificate).hexdigest() if certificate else ""
            if not hmac.compare_digest(fingerprint, actual):
                raise ValueError("TLS fingerprint mismatch. No command was sent.")
            secure.settimeout(55)
            secure.sendall((json.dumps(request) + "\n").encode("utf-8"))
            with secure.makefile("rb") as response:
                line = response.readline(MAX_RESPONSE + 1)
            if len(line) > MAX_RESPONSE or not line.endswith(b"\n"):
                raise ValueError("Invalid response from the gateway")
            result = json.loads(line)
            if not isinstance(result, dict) or not isinstance(result.get("ok"), bool):
                raise ValueError("Invalid response from the gateway")
            return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("status", "pair"))
    parser.add_argument("host", help="IP address shown by the Android app")
    parser.add_argument("address", nargs="?", help="Bluetooth MAC address for the pair command")
    parser.add_argument("--fingerprint", type=sha256_fingerprint, required=True)
    parser.add_argument("--port", type=int, default=8735)
    args = parser.parse_args()

    if args.command == "pair" and not re.fullmatch(r"(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}", args.address or ""):
        parser.error("pair requires a Bluetooth address like AA:BB:CC:DD:EE:FF")
    if args.command == "status" and args.address is not None:
        parser.error("status takes the gateway address only")

    try:
        token = getpass.getpass("Owner token shown by the app: ").strip()
        if not re.fullmatch(r"[0-9a-f]{64}", token):
            parser.error("the owner token is 64 lowercase hexadecimal characters")
        request = {"protocol": PROTOCOL, "command": args.command, "token": token}
        if args.command == "pair":
            pin = getpass.getpass("Six-digit pvvx PIN: ")
            if not re.fullmatch(r"[0-9]{6}", pin):
                parser.error("the PIN must contain exactly six digits")
            request.update(address=args.address, pin=pin)
        result = exchange(args.host, args.port, args.fingerprint, request)
    except (OSError, ValueError) as error:
        print(f"Gateway request failed: {error}", file=sys.stderr)
        return 1

    print(json.dumps(result, indent=2))
    return 0 if result["ok"] else 1


if __name__ == "__main__":
    sys.exit(main())
