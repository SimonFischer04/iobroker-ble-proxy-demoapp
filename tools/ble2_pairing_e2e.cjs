const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
const { createRequire } = require("node:module");
const { join } = require("node:path");

// Mocha runs from the ble2 checkout, so the harness can package and install it.
const adapterDir = process.cwd();
const fromBle2 = createRequire(join(adapterDir, "package.json"));
const { tests } = fromBle2("@iobroker/testing");
const { allowNewDevices, sendToAdapter, startAdapter, waitForValue } =
    fromBle2("./test/integrationTests/helpers.js");

const { address, pin, fingerprint, token, scannerPort } =
    JSON.parse(readFileSync(0, "utf8"));
const scanner = `127.0.0.1:${scannerPort}`;

tests.integration(adapterDir, {
    controllerVersion: "7.2.2",
    loglevel: "info",
    defineAdditionalTests({ suite, it }) {
        suite("Android emulator pairing", (getHarness) => {
            it("decodes the pvvx advertisement and pairs the thermometer by PIN", async function () {
                this.timeout(120_000);
                const harness = getHarness();
                await startAdapter(harness, {
                    plugins: "atc",
                    pvvxFirmwareCheck: false,
                    remoteServers: scanner,
                    androidPairingGateway: `server:${scanner}`,
                    androidPairingFingerprint: fingerprint,
                    androidPairingToken: token,
                });
                await allowNewDevices(harness);
                const readings = { temperature: 26.01, humidity: 58.34, battery: 88, batteryVoltage: 2.985 };
                await Promise.all(Object.entries(readings).map(([field, value]) =>
                    waitForValue(harness, `${address}.${field}`, value, 30_000)
                ));

                // This is the sendTo command used by the Admin pairing button.
                const result = await sendToAdapter(harness, "pairAndroidDevice", { address, pin });
                assert.deepEqual(result, { result: "Pairing started." });
                await waitForValue(harness, "info.androidPairing", "Thermometer paired.", 60_000);
            });
        });
    },
});
