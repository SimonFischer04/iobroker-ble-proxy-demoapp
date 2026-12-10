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
const secondScanner = `127.0.0.2:${scannerPort}`;
const gatewayId = `server:${scanner}`;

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
                    remoteServers: `${scanner}\n${secondScanner}`,
                    androidPairingProfiles: JSON.stringify([
                        { gatewayId, fingerprint, token },
                        { gatewayId: `server:${secondScanner}`, fingerprint: "a".repeat(64), token: "b".repeat(64) },
                    ]),
                });
                await allowNewDevices(harness);
                const readings = { temperature: 26.01, humidity: 58.34, battery: 88, batteryVoltage: 2.985 };
                await Promise.all(Object.entries(readings).map(([field, value]) =>
                    waitForValue(harness, `${address}.${field}`, value, 30_000)
                ));

                const send = (command, message, timeout) =>
                    sendToAdapter(harness, `dm:${command}`, message, timeout);
                assert.equal((await send("instanceInfo", {})).apiVersion, "v3");
                const devices = await send("loadDevices", {});
                assert.equal(devices.add.find((device) => device.id === "local")?.enabled, false);
                const scanners = devices.add.filter((device) => device.id !== "local");
                assert.deepEqual(scanners.map((device) => device.id), [gatewayId, `server:${secondScanner}`]);
                assert.ok(scanners.every((device) => device.actions.some((action) => action.id === "pair")));

                // Follow the same action and dialogs as the gateway card in Device Manager.
                const form = await send("deviceAction", { deviceId: gatewayId, actionId: "pair" });
                assert.equal(form.type, "form");
                const advance = (message = {}, timeout) =>
                    send("actionProgress", { origin: form.origin, ...message }, timeout);
                const progress = await advance({ data: { address, pin } });
                assert.equal(progress.type, "progress");
                assert.equal(progress.progress.open, true);
                const finished = await advance({}, 60_000);
                assert.equal(finished.type, "progress");
                assert.equal(finished.progress.open, false);
                const status = await advance();
                assert.equal(status.type, "message");
                assert.equal(status.message, "Thermometer paired.");
                const result = await advance();
                assert.equal(result.type, "result");
            });
        });
    },
});
