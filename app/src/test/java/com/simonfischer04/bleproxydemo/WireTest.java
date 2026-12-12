package com.simonfischer04.bleproxydemo;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import org.json.JSONObject;
import org.junit.Test;

public class WireTest {
    @Test
    public void exportsScannerAndPairingCredentialsAsOneLine() throws Exception {
        String fingerprint = "a".repeat(64);
        String token = "b".repeat(64);
        String setup = Wire.gatewaySetup("192.168.1.42:8734", fingerprint, token);

        assertFalse(setup.contains("\n"));
        var data = new JSONObject(setup);
        assertEquals(4, data.length());
        assertEquals("ble-proxy-setup/1", data.getString("format"));
        assertEquals("192.168.1.42:8734", data.getString("scanner"));
        assertEquals(fingerprint, data.getString("fingerprint"));
        assertEquals(token, data.getString("token"));
    }

    @Test
    public void preservesServiceDataInScannerFormat() throws Exception {
        byte[] record = HexFormat.of().parseHex("02010603161a1805161a18ff80050941544331020af0");
        var frame = Wire.advertisement("a4:c1:38:12:34:56", -64, "random", true, record);
        var peripheral = frame.getJSONObject("peripheral");
        var advertisement = peripheral.getJSONObject("advertisement");
        assertEquals("discover", frame.getString("type"));
        assertEquals("a4c138123456", peripheral.getString("id"));
        assertEquals(-64, peripheral.getInt("rssi"));
        assertEquals("random", peripheral.getString("addressType"));
        assertTrue(peripheral.getBoolean("connectable"));
        assertEquals("ATC1", advertisement.getString("localName"));
        assertEquals(-16, advertisement.getInt("txPowerLevel"));

        var services = advertisement.getJSONArray("serviceData");
        assertEquals(2, services.length());
        assertEquals("181a", services.getJSONObject(0).getString("uuid"));
        assertEquals("Buffer", services.getJSONObject(1).getJSONObject("data").getString("type"));
        assertEquals("[255,128]", services.getJSONObject(1).getJSONObject("data").getJSONArray("data").toString());
    }

    @Test
    public void keepsSeparateManufacturerBlocksAndLastLegacyBlock() throws Exception {
        byte[] record = HexFormat.of().parseHex("04ff88ec0004ff4c0002");
        var advertisement = Wire.advertisement("a4:c1:38:12:34:56", -71, "unknown", false, record)
                .getJSONObject("peripheral").getJSONObject("advertisement");
        var blocks = advertisement.getJSONArray("manufacturerDataBlocks");
        assertEquals("[136,236,0]", blocks.getJSONObject(0).getJSONArray("data").toString());
        assertEquals("[76,0,2]", advertisement.getJSONObject("manufacturerData").getJSONArray("data").toString());
    }

    @Test
    public void normalizesUuidWidthsAndKeepsDataBeforeATruncatedField() {
        byte[] record = HexFormat.of().parseHex("030302180505785634121107fb349b5f80000080001000007856341209ff0102");
        var data = AdvertisementData.parse(record);
        assertEquals(2, data.serviceUuids.size());
        assertTrue(data.serviceUuids.contains("1802"));
        assertTrue(data.serviceUuids.contains("1234567800001000800000805f9b34fb"));
        assertTrue(data.manufacturerDataBlocks.isEmpty());
    }

    @Test
    public void validatesBluetoothAddressAndSixDigitPin() {
        assertEquals("a4:c1:38:12:34:56", Wire.address("A4:C1:38:12:34:56"));
        assertNull(Wire.address("A4:C1:38"));
        assertTrue(Wire.isPvvxPin("001234"));
        assertFalse(Wire.isPvvxPin("1234"));
        assertFalse(Wire.isPvvxPin("12 345"));
    }

    @Test
    public void boundsTheRequestAndRequiresNewline() throws IOException {
        assertEquals("123", Wire.readLine(input("123\n"), 3));
        assertThrows(IOException.class, () -> Wire.readLine(input("1234\n"), 3));
        assertThrows(EOFException.class, () -> Wire.readLine(input("123"), 3));
    }

    private static ByteArrayInputStream input(String value) {
        return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    }
}
