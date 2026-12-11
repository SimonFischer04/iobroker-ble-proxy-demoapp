package com.simonfischer04.bleproxydemo;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;

final class GatewayDiagnostics {
    private static final int MAX_EVENTS = 100;

    enum Channel {
        SCANNER("Scanner"), PAIRING("Secure pairing");

        final String label;

        Channel(String label) {
            this.label = label;
        }
    }

    record Advertisement(String address, int rssi, boolean connectable, Instant at) {}

    record Snapshot(String scanner, String pairingClient, String pairingDevice, long advertisements,
                    Advertisement lastAdvertisement, List<String> events) {}

    private final EnumMap<Channel, String> clients = new EnumMap<>(Channel.class);
    private final ArrayDeque<String> events = new ArrayDeque<>();
    private String pairingDevice;
    private long advertisements;
    private Advertisement lastAdvertisement;

    synchronized void event(String message) {
        if (events.size() == MAX_EVENTS) {
            events.removeFirst();
        }
        events.addLast(Instant.now() + "  " + message);
    }

    synchronized void connected(Channel channel, String peer) {
        clients.put(channel, peer);
        event(channel.label + " client connected " + peer);
    }

    synchronized void disconnected(Channel channel, String peer) {
        clients.remove(channel, peer);
        event(channel.label + " client disconnected " + peer);
    }

    synchronized void pairing(String address) {
        pairingDevice = address;
    }

    synchronized void resetScan() {
        advertisements = 0;
        lastAdvertisement = null;
    }

    synchronized void advertisement(String address, int rssi, boolean connectable) {
        advertisements++;
        lastAdvertisement = new Advertisement(address, rssi, connectable, Instant.now());
    }

    synchronized Snapshot snapshot() {
        return new Snapshot(clients.get(Channel.SCANNER), clients.get(Channel.PAIRING), pairingDevice,
                advertisements, lastAdvertisement, new ArrayList<>(events));
    }
}
