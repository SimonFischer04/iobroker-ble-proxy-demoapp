package com.simonfischer04.bleproxydemo;

import android.bluetooth.BluetoothDevice;
import android.os.Build;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

import org.json.JSONException;
import org.json.JSONObject;

final class LanServers implements Closeable {
    static final int SCAN_PORT = 8734;
    static final int PAIR_PORT = 8735;

    private final SingleClientServer scanner;
    private final SingleClientServer pairing;
    private final ArrayBlockingQueue<String> scanFrames = new ArrayBlockingQueue<>(256);
    private final Object scanState = new Object();
    private String driverState = "unknown";
    private boolean scanning;
    private boolean scannerHasClient;

    LanServers(ProxyIdentity identity, Function<String, BluetoothDevice> findDevice,
               PairingController controller, GatewayDiagnostics diagnostics) throws IOException {
        SSLServerSocket secure = (SSLServerSocket) identity.tls().getServerSocketFactory()
                .createServerSocket();
        try {
            secure.setEnabledProtocols(Arrays.stream(secure.getSupportedProtocols())
                    .filter(protocol -> protocol.equals("TLSv1.3") || protocol.equals("TLSv1.2"))
                    .toArray(String[]::new));
            bind(secure, PAIR_PORT);
            scanner = new SingleClientServer(bind(new ServerSocket(), SCAN_PORT), "ble-scanner",
                    GatewayDiagnostics.Channel.SCANNER, diagnostics, this::scan);
        } catch (IOException | RuntimeException error) {
            secure.close();
            throw error;
        }
        pairing = new SingleClientServer(secure, "ble-pairing", GatewayDiagnostics.Channel.PAIRING,
                diagnostics, client -> handlePairing((SSLSocket) client, identity, findDevice, controller, diagnostics));
    }

    private static ServerSocket bind(ServerSocket socket, int port) throws IOException {
        try {
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(port));
            return socket;
        } catch (IOException error) {
            socket.close();
            throw error;
        }
    }

    void start() {
        scanner.start();
        pairing.start();
    }

    void updateScanner(boolean scanning, String state) {
        synchronized (scanState) {
            this.scanning = scanning;
            driverState = state;
            enqueue(driverFrame());
            enqueue(connectionFrame());
        }
    }

    void advertise(JSONObject frame) {
        synchronized (scanState) {
            enqueue(frame.toString());
        }
    }

    private void enqueue(String frame) {
        if (scannerHasClient && !scanFrames.offer(frame)) {
            scanFrames.poll();
            scanFrames.offer(frame);
        }
    }

    private String driverFrame() {
        return Wire.object("type", "driverState", "driverState", driverState).toString();
    }

    private String connectionFrame() {
        return Wire.object("type", scanning ? "connected" : "disconnected").toString();
    }

    private void scan(Socket client) throws IOException, InterruptedException {
        String startDriver;
        String startConnection;
        synchronized (scanState) {
            scanFrames.clear();
            scannerHasClient = true;
            startDriver = driverFrame();
            startConnection = connectionFrame();
        }
        try {
            client.setKeepAlive(true);
            var output = client.getOutputStream();
            Wire.writeLine(output, startDriver);
            Wire.writeLine(output, startConnection);
            while (!client.isClosed()) {
                String frame = scanFrames.poll(5, TimeUnit.SECONDS);
                if (frame == null) {
                    synchronized (scanState) {
                        frame = connectionFrame();
                    }
                }
                Wire.writeLine(output, frame);
            }
        } finally {
            synchronized (scanState) {
                scannerHasClient = false;
                scanFrames.clear();
            }
        }
    }

    private static void handlePairing(SSLSocket client, ProxyIdentity identity,
                                      Function<String, BluetoothDevice> findDevice,
                                      PairingController controller, GatewayDiagnostics diagnostics)
            throws IOException, InterruptedException {
        client.setSoTimeout(8_000);
        try {
            client.startHandshake();
        } catch (IOException error) {
            diagnostics.event("Secure pairing TLS handshake failed");
            Log.d("BleProxyTls", "Pairing control handshake failed", error);
            throw error;
        }
        JSONObject response;
        try {
            var input = new BufferedInputStream(client.getInputStream());
            var request = new JSONObject(Wire.readLine(input, 4096));
            response = handleCommand(request, identity, findDevice, controller, diagnostics);
        } catch (JSONException error) {
            response = error("invalid_request");
        }
        if (response.has("error")) {
            diagnostics.event("Secure pairing request failed: " + response.optString("error"));
        }
        Wire.writeLine(client.getOutputStream(), response.toString());
    }

    private static JSONObject handleCommand(JSONObject request, ProxyIdentity identity,
                                            Function<String, BluetoothDevice> findDevice,
                                            PairingController controller, GatewayDiagnostics diagnostics)
            throws InterruptedException {
        if (!(request.opt("token") instanceof String token) || !identity.authenticates(token)) {
            return error("unauthorized");
        }
        if (!Wire.PAIRING_PROTOCOL.equals(request.opt("protocol"))) {
            return error("unknown_protocol");
        }
        if ("status".equals(request.opt("command"))) {
            diagnostics.event("Secure pairing status requested");
            return Wire.object("ok", true, "protocol", Wire.PAIRING_PROTOCOL,
                    "androidApi", Build.VERSION.SDK_INT, "pinVariant", BluetoothDevice.PAIRING_VARIANT_PIN);
        }
        if (!"pair".equals(request.opt("command")) || !(request.opt("address") instanceof String address)
                || !(request.opt("pin") instanceof String pin) || !Wire.isPvvxPin(pin)) {
            return error("invalid_request");
        }
        String normalized = Wire.address(address);
        if (normalized == null) {
            return error("invalid_address");
        }
        BluetoothDevice device = findDevice.apply(normalized);
        if (device == null) {
            return error("device_not_seen");
        }
        try {
            var result = controller.pair(device, normalized, pin)
                    .get(PairingController.TIMEOUT_MS + 1000, TimeUnit.MILLISECONDS);
            boolean bonded = result.state().equals("bonded") || result.state().equals("already_bonded");
            return Wire.object("ok", bonded, "address", normalized, "state", result.state(),
                    "pinDelivery", result.pinDelivery(),
                    "pairingVariant", result.variant() != null ? result.variant() : JSONObject.NULL);
        } catch (TimeoutException error) {
            return error("timed_out");
        } catch (ExecutionException error) {
            return error("pairing_failed");
        }
    }

    private static JSONObject error(String code) {
        return Wire.object("ok", false, "error", code);
    }

    @Override
    public void close() {
        scanner.close();
        pairing.close();
    }

    @FunctionalInterface
    private interface Session {
        void run(Socket socket) throws IOException, InterruptedException;
    }

    private static final class SingleClientServer {
        private final ServerSocket socket;
        private final Thread thread;
        private final GatewayDiagnostics.Channel channel;
        private final GatewayDiagnostics diagnostics;
        private Socket client;

        SingleClientServer(ServerSocket socket, String name, GatewayDiagnostics.Channel channel,
                           GatewayDiagnostics diagnostics, Session session) {
            this.socket = socket;
            this.channel = channel;
            this.diagnostics = diagnostics;
            thread = new Thread(() -> serve(session), name);
        }

        void start() {
            thread.start();
        }

        private void serve(Session session) {
            while (!socket.isClosed()) {
                try (Socket next = socket.accept()) {
                    synchronized (this) {
                        if (socket.isClosed()) {
                            return;
                        }
                        client = next;
                    }
                    String peer = next.getRemoteSocketAddress().toString();
                    diagnostics.connected(channel, peer);
                    try {
                        session.run(next);
                    } finally {
                        diagnostics.disconnected(channel, peer);
                    }
                } catch (IOException ignored) {
                    // A client can disappear or fail TLS independently of the listener.
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    return;
                } finally {
                    synchronized (this) {
                        client = null;
                    }
                }
            }
        }

        synchronized void close() {
            closeQuietly(socket);
            if (client != null) {
                closeQuietly(client);
            }
            thread.interrupt();
        }

        private static void closeQuietly(Closeable resource) {
            try {
                resource.close();
            } catch (IOException ignored) {
                // Continue shutting down the other resources.
            }
        }
    }
}
