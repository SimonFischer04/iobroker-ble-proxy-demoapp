package com.simonfischer04.bleproxydemo;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class GatewayDiagnosticsTest {
    @Test
    public void tracksScannerAndPairingClientsSeparately() {
        var log = new GatewayDiagnostics();
        log.connected(GatewayDiagnostics.Channel.SCANNER, "10.0.0.1:50000");
        log.connected(GatewayDiagnostics.Channel.PAIRING, "10.0.0.1:50001");
        log.pairing("00:11:22:33:44:55");
        log.disconnected(GatewayDiagnostics.Channel.PAIRING, "10.0.0.1:50001");

        var snapshot = log.snapshot();
        assertEquals("10.0.0.1:50000", snapshot.scanner());
        assertNull(snapshot.pairingClient());
        assertEquals("00:11:22:33:44:55", snapshot.pairingDevice());
        assertTrue(snapshot.events().get(2).endsWith("Secure pairing client disconnected 10.0.0.1:50001"));
    }

    @Test
    public void keepsRecentEventsAndLastAdvertisement() {
        var log = new GatewayDiagnostics();
        for (int i = 0; i < 105; i++) {
            log.event("Event " + i);
        }
        log.advertisement("00:11:22:33:44:55", -72, false);
        var snapshot = log.snapshot();
        assertEquals(100, snapshot.events().size());
        assertTrue(snapshot.events().get(0).endsWith("Event 5"));
        assertEquals(1, snapshot.advertisements());
        assertEquals(-72, snapshot.lastAdvertisement().rssi());
        log.resetScan();
        assertEquals(0, log.snapshot().advertisements());
        assertNull(log.snapshot().lastAdvertisement());
    }
}
