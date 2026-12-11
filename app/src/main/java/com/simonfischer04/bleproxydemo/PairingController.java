package com.simonfischer04.bleproxydemo;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;

final class PairingController {
    static final int TIMEOUT_MS = 45_000;

    record Result(String state, String pinDelivery, Integer variant) {}

    private final Handler main = new Handler(Looper.getMainLooper());
    private final GatewayDiagnostics diagnostics;
    private Pending pending;
    private boolean closed;

    PairingController(GatewayDiagnostics diagnostics) {
        this.diagnostics = diagnostics;
    }

    private static final class Pending {
        final BluetoothDevice device;
        final CompletableFuture<Result> result;
        final Runnable timeout;
        byte[] pin;
        String delivery = "not_requested";
        Integer variant;

        Pending(BluetoothDevice device, byte[] pin, CompletableFuture<Result> result, Runnable timeout) {
            this.device = device;
            this.pin = pin;
            this.result = result;
            this.timeout = timeout;
        }

        void erasePin() {
            if (pin != null) {
                Arrays.fill(pin, (byte) 0);
                pin = null;
            }
        }
    }

    CompletableFuture<Result> pair(BluetoothDevice device, String address, String pin) {
        CompletableFuture<Result> outcome = new CompletableFuture<>();
        outcome.thenAccept(result -> diagnostics.event("Bond result for " + address
                + ": " + result.state() + ", PIN " + result.pinDelivery()
                + ", variant " + (result.variant() == null ? "unknown" : result.variant())));
        byte[] bytes = pin.getBytes(StandardCharsets.US_ASCII);
        main.post(() -> begin(device, bytes, outcome));
        return outcome;
    }

    @SuppressLint("MissingPermission")
    private void begin(BluetoothDevice device, byte[] pin, CompletableFuture<Result> outcome) {
        try {
            if (closed) {
                outcome.complete(new Result("gateway_stopped", "not_requested", null));
            } else if (pending != null) {
                outcome.complete(new Result("busy", "not_requested", null));
            } else if (device.getBondState() == BluetoothDevice.BOND_BONDED) {
                outcome.complete(new Result("already_bonded", "not_requested", null));
            } else if (device.getBondState() == BluetoothDevice.BOND_BONDING) {
                outcome.complete(new Result("already_pairing", "not_requested", null));
            } else {
                Runnable timeout = () -> finish("timed_out");
                pending = new Pending(device, pin, outcome, timeout);
                diagnostics.pairing(device.getAddress());
                if (device.createBond()) {
                    diagnostics.event("Android accepted createBond for " + device.getAddress());
                    main.postDelayed(timeout, TIMEOUT_MS);
                } else {
                    finish("not_started");
                }
            }
        } catch (SecurityException error) {
            if (pending != null && pending.result == outcome) {
                finish("permission_denied");
            } else {
                outcome.complete(new Result("permission_denied", "not_requested", null));
            }
        } finally {
            if (pending == null || pending.result != outcome) {
                Arrays.fill(pin, (byte) 0);
            }
        }
    }

    @SuppressWarnings("deprecation")
    void receive(Intent intent) {
        if (pending == null) {
            return;
        }
        BluetoothDevice device = Build.VERSION.SDK_INT >= 33
                ? intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class)
                : intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
        if (!pending.device.equals(device)) {
            return;
        }

        if (BluetoothDevice.ACTION_PAIRING_REQUEST.equals(intent.getAction())) {
            int variant = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, -1);
            diagnostics.event("Android requested pairing with variant " + variant);
            respondToPairingRequest(variant);
        } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(intent.getAction())) {
            int state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR);
            int previous = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR);
            diagnostics.event("Android bond state " + bondState(previous) + " → " + bondState(state));
            if (state == BluetoothDevice.BOND_BONDED) {
                finish("bonded");
            } else if (state == BluetoothDevice.BOND_NONE) {
                finish("not_bonded");
            }
        }
    }

    @SuppressLint("MissingPermission")
    @SuppressWarnings("deprecation")
    private void respondToPairingRequest(int variant) {
        if (pending.pin == null) {
            return;
        }
        pending.variant = variant;
        try {
            // The public setPin API only documents this pairing variant.
            if (variant != BluetoothDevice.PAIRING_VARIANT_PIN) {
                pending.delivery = "system_dialog";
            } else {
                pending.delivery = pending.device.setPin(pending.pin)
                        ? "submitted" : "platform_rejected";
            }
        } catch (SecurityException error) {
            pending.delivery = "platform_rejected";
        } finally {
            diagnostics.event("PIN delivery: " + pending.delivery);
            pending.erasePin();
        }
    }

    void close() {
        closed = true;
        finish("gateway_stopped");
    }

    private void finish(String state) {
        Pending attempt = pending;
        if (attempt != null) {
            pending = null;
            diagnostics.pairing(null);
            main.removeCallbacks(attempt.timeout);
            attempt.erasePin();
            attempt.result.complete(new Result(state, attempt.delivery, attempt.variant));
        }
    }

    private static String bondState(int state) {
        return switch (state) {
            case BluetoothDevice.BOND_NONE -> "none";
            case BluetoothDevice.BOND_BONDING -> "bonding";
            case BluetoothDevice.BOND_BONDED -> "bonded";
            default -> "unknown (" + state + ")";
        };
    }
}
