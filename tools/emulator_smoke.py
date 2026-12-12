"""CI test with an Android emulator and a synthetic pvvx-style BLE peripheral."""

import asyncio
import base64
import ipaddress
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import sys
import tempfile
import threading
import time
import xml.etree.ElementTree as ET

from bumble.device import Device
from bumble.hci import Address
from bumble.keys import MemoryKeyStore
from bumble.pairing import PairingConfig, PairingDelegate
from bumble.transport import open_transport

from proxy import PROTOCOL, exchange


PACKAGE = "com.simonfischer04.bleproxydemo"
ADDRESS = "F0:F1:F2:F3:F4:F5"
PASSKEY = "123456"
PVVX_DATA = "F5F4F3F2F1F0290ACA16A90B582B01"
ADVERTISEMENT = bytes.fromhex("02010612161A18" + PVVX_DATA)
SCANNER_PORT = 18734
PAIR_PORT = 8735


class TestPasskey(PairingDelegate):
    async def generate_passkey(self):
        return int(PASSKEY)


def adb(*arguments, timeout=30):
    return subprocess.check_output(["adb", *arguments], text=True, timeout=timeout)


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


def tap(node):
    x1, y1, x2, y2 = (int(value) for value in re.findall(r"\d+", node.get("bounds", "")))
    adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))


def check_screenshot(*, allowed):
    # API 36 screencap emits a four-word header followed by RGBA pixels.
    deadline = time.monotonic() + 5
    while time.monotonic() < deadline:
        screenshot = subprocess.check_output(["adb", "exec-out", "screencap"], timeout=30)
        width, height, _, _ = struct.unpack_from("<4I", screenshot)
        assert len(screenshot) == 16 + width * height * 4
        points = [16 + (y * width + x) * 4
                  for x in (width // 5, width // 2, width * 4 // 5)
                  for y in (height // 3, height // 2, height * 2 // 3)]
        if any(sum(screenshot[i:i + 3]) > 600 for i in points) == allowed:
            return
        time.sleep(0.2)
    raise AssertionError(f"Screenshot capture did not become {'allowed' if allowed else 'blocked'}")


def check_screenshot_visibility():
    def token_button(label):
        return wait_for_ui(lambda node: node.get("text", "").lower() == label, f"{label} missing")

    check_screenshot(allowed=True)
    tap(token_button("show owner token"))
    hide = token_button("hide owner token")
    check_screenshot(allowed=False)
    tap(hide)
    token_button("show owner token")
    check_screenshot(allowed=True)
    print("Screenshot capture follows owner token visibility", flush=True)


def export_gateway_setup(test_apk):
    adb("install", "-g", "-t", test_apk)
    lines = []
    ready = threading.Event()
    command = ["adb", "shell", "am", "instrument", "-w", "-r",
               f"{PACKAGE}.test/{PACKAGE}.GatewaySetupInstrumentation"]
    with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True) as process:
        def read_output():
            for line in process.stdout:
                lines.append(line)
                if line.strip() == "INSTRUMENTATION_STATUS: clipboardReady=true":
                    ready.set()

        reader = threading.Thread(target=read_output, daemon=True)
        reader.start()
        try:
            if not ready.wait(30):
                raise AssertionError("Clipboard instrumentation did not start")
            fingerprint = start_gateway_ui()
            copy = wait_for_ui(
                lambda node: node.get("text", "").lower() == "copy setup for ble2"
                and node.get("enabled") == "true",
                "Copy setup button unavailable",
            )
            tap(copy)
            process.wait(timeout=20)
        finally:
            if process.poll() is None:
                process.kill()
            reader.join()
    result = "".join(lines)
    match = re.search(r"^INSTRUMENTATION_RESULT: setupBase64=([A-Za-z0-9+/=]+)$", result, re.M)
    if "INSTRUMENTATION_CODE: -1" not in result or not match:
        error = re.search(r"^INSTRUMENTATION_RESULT: error=(.*)$", result, re.M)
        raise AssertionError(f"Clipboard test failed: {error[1] if error else 'missing result'}")
    exported = base64.b64decode(match[1], validate=True).decode("utf-8")
    setup = json.loads(exported)
    # The emulator can have concurrent Wi-Fi and Ethernet addresses. Validate the
    # exported endpoint before ble2 rewrites it to the adb-forwarded host and port.
    host, _, port = setup.get("scanner", "").partition(":")
    try:
        address = ipaddress.IPv4Address(host)
    except ValueError:
        raise AssertionError("Invalid exported scanner address") from None
    assert address.is_private and not address.is_loopback and port == "8734", "Invalid exported scanner endpoint"
    assert setup.get("fingerprint") == fingerprint, "Exported fingerprint differs from the app display"
    assert re.fullmatch(r"[a-f0-9]{64}", setup.get("token", "")), "Invalid exported owner token"
    print("Read the gateway setup from the Android clipboard", flush=True)
    return exported, setup


def start_gateway_ui():
    adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")
    button = wait_for_ui(lambda n: n.get("text", "").lower() == "start gateway", "Start button missing")
    tap(button)

    return wait_for_ui(
        lambda n: re.fullmatch(r"[a-f0-9]{64}", n.get("text", "")), "TLS fingerprint missing"
    ).get("text")


def start_gateway(apk, test_apk):
    adb("install", "-g", apk)
    adb("shell", "svc", "bluetooth", "enable")
    adb("shell", "cmd", "location", "set-location-enabled", "true")
    adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
    adb("shell", "wm", "dismiss-keyguard")
    exported, setup = export_gateway_setup(test_apk)
    adb("shell", "am", "force-stop", PACKAGE)
    fingerprint = start_gateway_ui()
    check_screenshot_visibility()
    assert setup["fingerprint"] == fingerprint, "The gateway TLS identity changed after restart"

    adb("forward", "--no-rebind", f"tcp:{SCANNER_PORT}", "tcp:8734")
    adb("forward", "--no-rebind", f"tcp:{PAIR_PORT}", "tcp:8735")
    return exported, setup


def check_pairing_endpoint(fingerprint, token):
    request = {"protocol": PROTOCOL, "command": "status", "token": token}
    reply = exchange("127.0.0.1", PAIR_PORT, fingerprint, request)
    assert reply == {"ok": True, "protocol": PROTOCOL, "androidApi": 36, "pinVariant": 0}, reply
    print("TLS server and pinned certificate verified on Android API 36", flush=True)
    reply = exchange("127.0.0.1", PAIR_PORT, fingerprint, request | {"token": "0" * 64})
    assert reply == {"ok": False, "error": "unauthorized"}, reply

def run_ble2_test(adapter_dir, exported):
    adapter_dir = Path(adapter_dir).resolve()
    test = Path(__file__).with_name("ble2_pairing_e2e.cjs").resolve()
    config = {
        "address": ADDRESS.lower(),
        "pin": PASSKEY,
        "exportedSetup": exported,
        "scannerPort": SCANNER_PORT,
    }
    with tempfile.TemporaryDirectory(prefix="ble2-emulator-") as test_dir:
        subprocess.run(
            ["node", str(adapter_dir / "node_modules/mocha/bin/mocha.js"),
             "--no-config", "--no-package", "--exit", "--fail-zero",
             "--grep", "Android emulator pairing", str(test)],
            cwd=adapter_dir,
            input=json.dumps(config),
            env=os.environ | {"TMPDIR": test_dir},
            text=True,
            check=True,
            timeout=420,
        )


async def main(apk, test_apk, adapter_dir):
    exported, setup = await asyncio.to_thread(start_gateway, apk, test_apk)
    await asyncio.to_thread(check_pairing_endpoint, setup["fingerprint"], setup["token"])
    async with await open_transport("android-netsim:name=pvvx-fixture") as transport:
        device = Device.with_hci("pvvx-fixture", Address(ADDRESS), transport.source, transport.sink)
        keystore = MemoryKeyStore()
        device.keystore = keystore
        device.pairing_config_factory = lambda _: PairingConfig(
            sc=True, mitm=True, bonding=True, delegate=TestPasskey(PairingDelegate.DISPLAY_OUTPUT_ONLY)
        )
        await device.power_on()
        await device.start_advertising(advertising_data=ADVERTISEMENT, auto_restart=True)
        await asyncio.to_thread(run_ble2_test, adapter_dir, exported)
        bonds = await keystore.get_all()
        assert any(keys.ltk and keys.ltk.authenticated for _, keys in bonds), (
            "The simulated thermometer did not store an authenticated BLE bond"
        )
        await asyncio.to_thread(check_diagnostics)
        print("Virtual thermometer confirmed an authenticated bond with Android", flush=True)


def check_diagnostics():
    button = wait_for_ui(lambda n: n.get("text", "").lower() == "diagnostics", "Diagnostics button missing")
    tap(button)
    wait_for_ui(
        lambda n: all(message in n.get("text", "") for message in (
            "Scanner client connected", "Secure pairing client connected", "Android bond state",
            "Bond result for", "bonded, PIN submitted",
        )),
        "Diagnostics log is missing scanner or pairing events",
    )


if __name__ == "__main__":
    try:
        asyncio.run(main(sys.argv[1], sys.argv[2], sys.argv[3]))
    except Exception:
        print(adb("logcat", "-d", "-s", "BleProxyTls:D", "AndroidRuntime:E"), flush=True)
        raise
