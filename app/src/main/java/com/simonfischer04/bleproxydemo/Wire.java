package com.simonfischer04.bleproxydemo;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class Wire {
    static final String PAIRING_PROTOCOL = "ble-proxy-pairing/1";
    private static final Pattern MAC = Pattern.compile("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}");
    private static final Pattern PIN = Pattern.compile("[0-9]{6}");

    static String address(String value) {
        return MAC.matcher(value).matches() ? value.toLowerCase(Locale.ROOT) : null;
    }

    static boolean isPvvxPin(String value) {
        return PIN.matcher(value).matches();
    }

    static String gatewaySetup(String scanner, String fingerprint, String token) {
        return object("format", "ble-proxy-setup/1", "scanner", scanner,
                "fingerprint", fingerprint, "token", token).toString();
    }

    static JSONObject advertisement(
            String address, int rssi, String addressType, boolean connectable, byte[] bytes) {
        AdvertisementData data = AdvertisementData.parse(bytes);
        JSONArray serviceData = new JSONArray();
        for (var service : data.serviceData) {
            serviceData.put(object("uuid", service.uuid(), "data", buffer(service.data())));
        }
        var advertisement = object("serviceUuids", new JSONArray(data.serviceUuids),
                "serviceData", serviceData);
        if (data.localName != null) {
            put(advertisement, "localName", data.localName);
        }
        if (data.txPowerLevel != null) {
            put(advertisement, "txPowerLevel", data.txPowerLevel);
        }
        if (!data.manufacturerDataBlocks.isEmpty()) {
            var blocks = new JSONArray();
            for (byte[] block : data.manufacturerDataBlocks) {
                blocks.put(buffer(block));
            }
            put(advertisement, "manufacturerDataBlocks", blocks);
            put(advertisement, "manufacturerData", blocks.opt(blocks.length() - 1));
        }

        String id = address.replace(":", "");
        return object("type", "discover", "peripheral", object(
                "id", id, "uuid", id, "address", address, "addressType", addressType,
                "connectable", connectable, "rssi", rssi, "advertisement", advertisement));
    }

    static JSONObject object(Object... pairs) {
        var object = new JSONObject();
        for (int i = 0; i < pairs.length; i += 2) {
            put(object, (String) pairs[i], pairs[i + 1]);
        }
        return object;
    }

    private static JSONObject buffer(byte[] bytes) {
        var values = new JSONArray();
        for (byte value : bytes) {
            values.put(value & 0xff);
        }
        return object("type", "Buffer", "data", values);
    }

    private static void put(JSONObject target, String key, Object value) {
        try {
            target.put(key, value);
        } catch (JSONException error) {
            throw new IllegalArgumentException("Invalid scanner output", error);
        }
    }

    static void writeLine(OutputStream output, String json) throws IOException {
        output.write((json + "\n").getBytes(StandardCharsets.UTF_8));
        output.flush();
    }

    static String readLine(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        while (buffer.size() <= limit) {
            int next = input.read();
            if (next == -1) {
                throw new EOFException("Incomplete request");
            }
            if (next == '\n') {
                return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
            }
            buffer.write(next);
        }
        throw new IOException("Request too long");
    }
}
