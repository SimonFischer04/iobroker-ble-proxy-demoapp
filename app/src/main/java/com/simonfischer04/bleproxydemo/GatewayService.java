package com.simonfischer04.bleproxydemo;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.util.Log;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.util.LruCache;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class GatewayService extends Service {
    static final String FILTERED = "filtered";
    private static final String STOP = "com.simonfischer04.bleproxydemo.STOP";
    private static final String CHANNEL = "ble_gateway";
    private static final int NOTIFICATION = 1;
    private static final long SEEN_FOR_MS = 5 * 60 * 1000L;
    private static final ExecutorService SERVER_SETUP = Executors.newSingleThreadExecutor();

    record Status(boolean running, String message, String fingerprint, String token) {}

    private record SeenDevice(BluetoothDevice device, long elapsedMs, int rssi, boolean connectable) {}

    private static Status status = new Status(false, "", null, null);
    static final GatewayDiagnostics DIAGNOSTICS = new GatewayDiagnostics();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final PairingController pairing = new PairingController(DIAGNOSTICS);
    private final LruCache<String, SeenDevice> devices = new LruCache<>(512);
    private BluetoothAdapter bluetooth;
    private BluetoothLeScanner activeScanner;
    private LanServers servers;
    private ProxyIdentity identity;
    private boolean filtered;
    private boolean registered;
    private boolean started;
    private volatile boolean destroyed;

    static Status status() {
        return status;
    }

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) {
                updateBluetooth();
            } else {
                pairing.receive(intent);
            }
        }
    };

    private final ScanCallback callback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            forward(result);
        }

        @Override
        public void onBatchScanResults(List<ScanResult> results) {
            results.forEach(GatewayService.this::forward);
        }

        @Override
        public void onScanFailed(int errorCode) {
            activeScanner = null;
            publishScanState(false, "driverError", "BLE scan failed (" + errorCode + ")");
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (started) {
            return START_NOT_STICKY;
        }
        started = true;
        filtered = intent.getBooleanExtra(FILTERED, true);
        DIAGNOSTICS.resetScan();
        DIAGNOSTICS.event("Gateway startup on Android API " + Build.VERSION.SDK_INT);
        try {
            startForeground(NOTIFICATION, notification());
        } catch (SecurityException error) {
            failStartup("Bluetooth permission is required to run the gateway.");
            return START_NOT_STICKY;
        }
        status = new Status(true, "Starting gateway…", null, null);
        BluetoothManager manager = getSystemService(BluetoothManager.class);
        bluetooth = manager == null ? null : manager.getAdapter();
        registerBluetoothReceiver();
        SERVER_SETUP.execute(this::openServers);
        return START_NOT_STICKY;
    }

    private Notification notification() {
        var manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(
                CHANNEL, getString(R.string.service_channel), NotificationManager.IMPORTANCE_LOW));
        var open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        var stop = PendingIntent.getService(this, 1,
                new Intent(this, GatewayService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_gateway)
                .setContentTitle(getString(R.string.service_running))
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, getString(R.string.stop_gateway), stop).build())
                .setOngoing(true)
                .build();
    }

    @SuppressWarnings("UnspecifiedRegisterReceiverFlag")
    private void registerBluetoothReceiver() {
        var actions = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
        actions.addAction(BluetoothDevice.ACTION_PAIRING_REQUEST);
        actions.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            // These protected broadcasts may originate in the Bluetooth system app.
            registerReceiver(receiver, actions, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(receiver, actions);
        }
        registered = true;
    }

    private void openServers() {
        if (destroyed) {
            return;
        }
        try {
            ProxyIdentity loaded = ProxyIdentity.load(this);
            if (destroyed) {
                return;
            }
            LanServers opened = new LanServers(loaded, this::recentDevice, pairing, DIAGNOSTICS);
            main.post(() -> {
                if (destroyed) {
                    opened.close();
                    return;
                }
                identity = loaded;
                servers = opened;
                updateBluetooth();
                opened.start();
            });
        } catch (GeneralSecurityException | IOException | RuntimeException error) {
            Log.w("BleProxyTls", "Could not initialize the BLE gateway", error);
            main.post(() -> {
                if (!destroyed) {
                    failStartup("Could not open scanner and pairing ports (8734 and 8735).");
                }
            });
        }
    }

    private void failStartup(String message) {
        DIAGNOSTICS.event(message);
        status = new Status(false, message, null, null);
        stopSelf();
    }

    private BluetoothDevice recentDevice(String address) {
        SeenDevice seen = devices.get(address);
        if (seen == null || SystemClock.elapsedRealtime() - seen.elapsedMs() > SEEN_FOR_MS) {
            DIAGNOSTICS.event("Pair request for " + address + ": device not seen recently");
            return null;
        }
        DIAGNOSTICS.event("Pair request for " + address + ": last advertisement "
                + (SystemClock.elapsedRealtime() - seen.elapsedMs()) + " ms ago, "
                + seen.rssi() + " dBm, connectable=" + seen.connectable());
        return seen.device();
    }

    @SuppressLint("MissingPermission")
    private void updateBluetooth() {
        if (servers == null) {
            return;
        }
        try {
            if (bluetooth == null || !bluetooth.isEnabled()) {
                stopScan();
                devices.evictAll();
                publishScanState(false, bluetooth == null ? "unsupported" : "poweredOff", "Bluetooth is off or unavailable.");
                return;
            }
            if (activeScanner != null) {
                return;
            }
            BluetoothLeScanner scanner = bluetooth.getBluetoothLeScanner();
            if (scanner == null) {
                publishScanState(false, "unsupported", "BLE scanning is unavailable.");
                return;
            }
            var settings = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
            scanner.startScan(filtered ? pvvxFilters() : Collections.emptyList(), settings, callback);
            activeScanner = scanner;
            publishScanState(true, "poweredOn", filtered ? "Scanning with pvvx filters" : "Scanning without filters");
        } catch (SecurityException error) {
            stopScan();
            devices.evictAll();
            publishScanState(false, "unauthorized", "Grant the Bluetooth and location permissions.");
        } catch (IllegalStateException error) {
            publishScanState(false, "driverError", "Bluetooth could not start scanning.");
        }
    }

    static List<ScanFilter> pvvxFilters() {
        var filters = new ArrayList<ScanFilter>();
        for (String id : new String[] {"181a", "fcd2", "fe95"}) {
            ParcelUuid uuid = ParcelUuid.fromString("0000" + id + "-0000-1000-8000-00805f9b34fb");
            filters.add(new ScanFilter.Builder().setServiceData(uuid, new byte[0]).build());
            filters.add(new ScanFilter.Builder().setServiceUuid(uuid).build());
        }
        return filters;
    }

    @SuppressLint("MissingPermission")
    private void forward(ScanResult scan) {
        if (destroyed || servers == null || activeScanner == null) {
            return;
        }
        BluetoothDevice device = scan.getDevice();
        String address = Wire.address(device.getAddress());
        if (address == null) {
            return;
        }
        boolean connectable = scan.isConnectable();
        devices.put(address, new SeenDevice(device, SystemClock.elapsedRealtime(), scan.getRssi(), connectable));
        DIAGNOSTICS.advertisement(address, scan.getRssi(), connectable);
        String type = "unknown";
        if (Build.VERSION.SDK_INT >= 35) {
            type = switch (device.getAddressType()) {
                case BluetoothDevice.ADDRESS_TYPE_PUBLIC -> "public";
                case BluetoothDevice.ADDRESS_TYPE_RANDOM -> "random";
                case BluetoothDevice.ADDRESS_TYPE_ANONYMOUS, BluetoothDevice.ADDRESS_TYPE_UNKNOWN -> "unknown";
                default -> "unknown";
            };
        }
        var record = scan.getScanRecord();
        servers.advertise(Wire.advertisement(address, scan.getRssi(), type, connectable,
                record == null ? null : record.getBytes()));
    }

    private void publishScanState(boolean scanning, String driverState, String message) {
        if (servers != null && !destroyed) {
            servers.updateScanner(scanning, driverState);
            DIAGNOSTICS.event("Scanner " + driverState + ": " + message);
            status = new Status(true, message, identity.fingerprint(), identity.ownerToken());
        }
    }

    @SuppressLint("MissingPermission")
    private void stopScan() {
        if (activeScanner != null) {
            try {
                activeScanner.stopScan(callback);
            } catch (IllegalStateException | SecurityException ignored) {
                // Bluetooth or its permission may already have been disabled.
            }
            activeScanner = null;
        }
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        if (registered) {
            unregisterReceiver(receiver);
        }
        stopScan();
        pairing.close();
        if (servers != null) {
            servers.close();
        }
        DIAGNOSTICS.event("Gateway stopped");
        if (status.running()) {
            status = new Status(false, "", null, null);
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
