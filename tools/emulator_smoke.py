"""CI test with an Android emulator and a synthetic pvvx-style BLE peripheral."""

import asyncio
import json
import re
import socket
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

from bumble.device import Device
from bumble.hci import Address
from bumble.pairing import PairingConfig, PairingDelegate
from bumble.transport import open_transport

from proxy import PROTOCOL, exchange


PACKAGE = "com.simonfischer04.bleproxydemo"
ADDRESS = "F0:F1:F2:F3:F4:F5"
PASSKEY = "123456"
PVVX_DATA = "F5F4F3F2F1F0290ACA16A90B582B01"
ADVERTISEMENT = bytes.fromhex("02010612161A18" + PVVX_DATA)
SCANNER_PORT = 18734
PAIR_PORT = 18735


class TestPasskey(PairingDelegate):
    async def generate_passkey(self):
        return int(PASSKEY)


def adb(*arguments):
    return subprocess.check_output(["adb", *arguments], text=True, timeout=30)


def screen_nodes():
    path = "/data/local/tmp/ble-proxy-ui.xml"
    adb("shell", "uiautomator", "dump", path)
    return ET.fromstring(adb("exec-out", "cat", path)).iter("node")


def wait_for_ui(predicate, message):
    deadline = time.monotonic() + 35
    labels = []
    while time.monotonic() < deadline:
        nodes = list(screen_nodes())
        labels = [node.get("text", "") for node in nodes if node.get("text")]
        for node in nodes:
            if predicate(node):
                return node
        time.sleep(0.5)
    labels = [label for label in labels if not re.fullmatch(r"[a-f0-9]{64}", label)]
    raise AssertionError(f"{message}. Visible labels: {labels}")


def start_gateway(apk):
    adb("install", "-g", apk)
    adb("shell", "svc", "bluetooth", "enable")
    adb("shell", "cmd", "location", "set-location-enabled", "true")
    adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
    adb("shell", "wm", "dismiss-keyguard")
    adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")
    button = wait_for_ui(lambda n: n.get("text", "").lower() == "start gateway", "Start button missing")
    x1, y1, x2, y2 = (int(value) for value in re.findall(r"\d+", button.get("bounds", "")))
    adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))

    fingerprint = wait_for_ui(
        lambda n: re.fullmatch(r"[a-f0-9]{64}", n.get("text", "")), "TLS fingerprint missing"
    ).get("text")
    prefs = ET.fromstring(adb("exec-out", "run-as", PACKAGE, "cat", "shared_prefs/pairing_identity.xml"))
    token = prefs.findtext("string[@name='owner_token']")
    if not token or not re.fullmatch(r"[a-f0-9]{64}", token):
        raise AssertionError("Owner token missing from the debug app")

    adb("forward", f"tcp:{SCANNER_PORT}", "tcp:8734")
    adb("forward", f"tcp:{PAIR_PORT}", "tcp:8735")
    return fingerprint, token


def check_scanner():
    states = set()
    with socket.create_connection(("127.0.0.1", SCANNER_PORT), timeout=10) as client:
        with client.makefile("rb") as messages:
            deadline = time.monotonic() + 35
            while time.monotonic() < deadline:
                frame = json.loads(messages.readline())
                states.add((frame["type"], frame.get("driverState")))
                peripheral = frame.get("peripheral", {})
                if peripheral.get("address") == ADDRESS.lower():
                    expected = {"uuid": "181a", "data": {"type": "Buffer", "data": list(bytes.fromhex(PVVX_DATA))}}
                    assert ("driverState", "poweredOn") in states, states
                    assert ("connected", None) in states, states
                    assert expected in peripheral["advertisement"]["serviceData"], peripheral
                    print("Android BLE scan forwarded the virtual thermometer's full pvvx packet", flush=True)
                    return
    raise AssertionError(f"No pvvx packet was forwarded by the emulator. Scanner states: {states}")


def check_pairing(fingerprint, token):
    request = {"protocol": PROTOCOL, "command": "status", "token": token}
    reply = exchange("127.0.0.1", PAIR_PORT, fingerprint, request)
    assert reply == {"ok": True, "protocol": PROTOCOL, "androidApi": 36, "pinVariant": 0}, reply
    print("TLS server and pinned certificate verified on Android API 36", flush=True)
    reply = exchange("127.0.0.1", PAIR_PORT, fingerprint, request | {"token": "0" * 64})
    assert reply == {"ok": False, "error": "unauthorized"}, reply

    reply = exchange("127.0.0.1", PAIR_PORT, fingerprint,
                     request | {"command": "pair", "address": ADDRESS, "pin": PASSKEY})
    print("Android pairing result:", json.dumps(reply), flush=True)
    assert isinstance(reply.get("pairingVariant"), int), reply
    if reply.get("pinDelivery") == "submitted":
        assert reply.get("state") == "bonded" and reply.get("ok") is True, reply
    else:
        # The system may require UI confirmation. The result must identify it.
        assert reply.get("pinDelivery") in {"system_dialog", "platform_rejected"}, reply
        assert reply.get("state") in {"not_bonded", "timed_out"} and reply.get("ok") is False, reply


async def main(apk):
    fingerprint, token = await asyncio.to_thread(start_gateway, apk)
    async with await open_transport("android-netsim:name=pvvx-fixture") as transport:
        device = Device.with_hci("pvvx-fixture", Address(ADDRESS), transport.source, transport.sink)
        device.pairing_config_factory = lambda _: PairingConfig(
            sc=True, mitm=True, bonding=True, delegate=TestPasskey(PairingDelegate.DISPLAY_OUTPUT_ONLY)
        )
        await device.power_on()
        await device.start_advertising(advertising_data=ADVERTISEMENT, auto_restart=True)
        await asyncio.to_thread(check_scanner)
        await asyncio.to_thread(check_pairing, fingerprint, token)


if __name__ == "__main__":
    try:
        asyncio.run(main(sys.argv[1]))
    except Exception:
        print(adb("logcat", "-d", "-s", "BleProxyTls:D", "AndroidRuntime:E"), flush=True)
        raise
