import hashlib
import json
from pathlib import Path
import socket
import ssl
import subprocess
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor

from proxy import exchange


class PairingTransportTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        temp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temp.cleanup)
        certificate = Path(temp.name, "certificate.pem")
        key = Path(temp.name, "key.pem")
        subprocess.run(
            ["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
             "-subj", "/CN=BLE Test", "-out", str(certificate), "-keyout", str(key)],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        cls.server = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        cls.server.num_tickets = 0
        cls.server.load_cert_chain(certificate, key)
        cls.fingerprint = hashlib.sha256(ssl.PEM_cert_to_DER_cert(certificate.read_text())).hexdigest()

    def test_sends_pin_after_matching_the_certificate(self):
        request = {"protocol": "ble-proxy-pairing/1", "command": "pair", "token": "test", "pin": "001234"}
        response, received = self.run_exchange(self.fingerprint, request)
        self.assertEqual(request, json.loads(received))
        self.assertEqual({"ok": True, "state": "bonded", "pinDelivery": "submitted"}, response)

    def test_wrong_certificate_does_not_receive_the_request(self):
        request = {"command": "pair", "token": "test", "pin": "001234"}
        response, received = self.run_exchange("0" * 64, request)
        self.assertIsInstance(response, ValueError)
        self.assertEqual(b"", received)

    def run_exchange(self, fingerprint, request):
        with socket.create_server(("127.0.0.1", 0)) as listener, ThreadPoolExecutor(max_workers=1) as worker:
            listener.settimeout(5)
            peer = worker.submit(self.serve, listener)
            host, port = listener.getsockname()
            try:
                response = exchange(host, port, fingerprint, request)
            except ValueError as error:
                response = error
            return response, peer.result(timeout=5)

    @classmethod
    def serve(cls, listener):
        connection, _ = listener.accept()
        with connection, cls.server.wrap_socket(connection, server_side=True) as secure:
            secure.settimeout(5)
            with secure.makefile("rb") as messages:
                received = messages.readline(4096)
            if received:
                secure.sendall(b'{"ok":true,"state":"bonded","pinDelivery":"submitted"}\n')
            return received


if __name__ == "__main__":
    unittest.main()
