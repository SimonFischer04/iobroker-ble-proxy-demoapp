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

const { address, pin, exportedSetup, scannerPort } =
    JSON.parse(readFileSync(0, "utf8"));
const setup = JSON.parse(exportedSetup);
const scanner = `127.0.0.1:${scannerPort}`;
const secondScanner = `127.0.0.2:${scannerPort}`;
const gatewayId = `server:${scanner}`;
const settingsId = "ble2.0.options.gatewaySettings";

tests.integration(adapterDir, {
    controllerVersion: "7.2.2",
    loglevel: "info",
    defineAdditionalTests({ suite, it }) {
        let savedSettings;
        const sendDm = (harness, command, message, timeout) =>
            sendToAdapter(harness, `dm:${command}`, message, timeout);

        suite("Android emulator pairing via Device Manager setup", (getHarness) => {
            it("imports two Android gateway setups using Add device", async function () {
                this.timeout(60_000);
                const harness = getHarness();
                await startAdapter(harness);
                const send = (command, message) => sendDm(harness, command, message);
                const instance = await send("instanceInfo", {});
                assert.equal(instance.apiVersion, "v3");
                assert.ok(instance.actions.some(({ id, title }) => id === "addDevice" && title === "Add device"));
                for (const gateway of [
                    // Replace only the endpoint so ble2 can reach the emulator over adb forwarding.
                    { ...setup, scanner },
                    { format: "ble-proxy-setup/1", scanner: secondScanner, fingerprint: "a".repeat(64), token: "b".repeat(64) },
                ]) {
                    const picker = await send("instanceAction", { actionId: "addDevice" });
                    assert.equal(picker.type, "form");
                    const form = await send("actionProgress", {
                        origin: picker.origin,
                        data: { deviceType: "remote" },
                    });
                    assert.equal(form.form.title, "Add remote gateway");
                    const saved = await send("actionProgress", {
                        origin: form.origin,
                        data: { androidSetup: JSON.stringify(gateway) },
                    });
                    assert.deepEqual(saved.result, { refresh: true });
                }
                savedSettings = (await harness.objects.getObjectAsync(settingsId))?.native.settings;
                assert.equal(typeof savedSettings, "string");
                assert.ok(!savedSettings.includes(setup.token));
            });
        });

        suite("Android emulator pairing", (getHarness) => {
            it("decodes the pvvx advertisement and pairs the thermometer by PIN", async function () {
                this.timeout(120_000);
                const harness = getHarness();
                assert.ok(savedSettings, "Device Manager saved gateway settings");
                await harness.objects.setObjectAsync(settingsId, {
                    type: "channel",
                    common: { name: "Gateway settings" },
                    native: { settings: savedSettings },
                });
                // Admin can save a stale instance form after the gateways have been configured.
                await startAdapter(harness, {
                    plugins: "atc",
                    pvvxFirmwareCheck: false,
                    remoteServers: "127.0.0.1:1",
                });
                await allowNewDevices(harness);
                const readings = { temperature: 26.01, humidity: 58.34, battery: 88, batteryVoltage: 2.985 };
                await Promise.all(Object.entries(readings).map(([field, value]) =>
                    waitForValue(harness, `${address}.${field}`, value, 30_000)
                ));

                const send = (command, message, timeout) =>
                    sendDm(harness, command, message, timeout);
                const devices = await send("loadDevices", {});
                assert.equal(devices.add.find((device) => device.id === "local")?.enabled, false);
                const scanners = devices.add.filter((device) => device.id !== "local");
                assert.deepEqual(scanners.map((device) => device.id), [gatewayId, `server:${secondScanner}`]);
                assert.ok(scanners.every((device) => device.actions.some((action) => action.id === "pair")));

                const topology = await sendToAdapter(harness, "getBluetoothTopology", {});
                assert.equal(topology.error, null);
                assert.deepEqual(
                    topology.result.bridges.map(({ id, kind }) => [id, kind]),
                    [[gatewayId, "android"], [`server:${secondScanner}`, "android"]],
                );
                const reception = topology.result.devices.find((device) => device.address === address);
                assert.ok(reception?.gateways.some(({ id }) => id === gatewayId));

                // Follow the same action and dialogs as the gateway card in Device Manager.
                const form = await send("deviceAction", { deviceId: gatewayId, actionId: "pair" });
                assert.equal(form.type, "form");
                assert.equal(form.form.title, "Pair Bluetooth device");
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
                assert.equal(status.message, "Bluetooth device paired.");
                const result = await advance();
                assert.equal(result.type, "result");
            });
        });
    },
});
