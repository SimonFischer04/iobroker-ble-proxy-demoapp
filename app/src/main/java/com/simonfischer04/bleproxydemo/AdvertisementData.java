package com.simonfischer04.bleproxydemo;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

final class AdvertisementData {
    record ServiceData(String uuid, byte[] data) {}

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    final Set<String> serviceUuids = new LinkedHashSet<>();
    final List<ServiceData> serviceData = new ArrayList<>();
    final List<byte[]> manufacturerDataBlocks = new ArrayList<>();
    String localName;
    Integer txPowerLevel;

    static AdvertisementData parse(byte[] record) {
        AdvertisementData result = new AdvertisementData();
        if (record == null) {
            return result;
        }

        for (int offset = 0; offset < record.length; ) {
            int size = record[offset++] & 0xff;
            if (size == 0 || size > record.length - offset) {
                break;
            }
            int type = record[offset] & 0xff;
            int data = offset + 1;
            int end = offset + size;
            switch (type) {
                case 0x02, 0x03 -> result.readServiceUuids(record, data, end, 2);
                case 0x04, 0x05 -> result.readServiceUuids(record, data, end, 4);
                case 0x06, 0x07 -> result.readServiceUuids(record, data, end, 16);
                case 0x08 -> {
                    if (result.localName == null) {
                        result.localName = new String(record, data, end - data, StandardCharsets.UTF_8);
                    }
                }
                case 0x09 -> result.localName = new String(record, data, end - data, StandardCharsets.UTF_8);
                case 0x0a -> {
                    if (data < end) {
                        result.txPowerLevel = (int) record[data];
                    }
                }
                case 0x16 -> result.readServiceData(record, data, end, 2);
                case 0x20 -> result.readServiceData(record, data, end, 4);
                case 0x21 -> result.readServiceData(record, data, end, 16);
                case 0xff -> {
                    if (end - data >= 2) {
                        result.manufacturerDataBlocks.add(Arrays.copyOfRange(record, data, end));
                    }
                }
                default -> { }
            }
            offset = end;
        }
        return result;
    }

    private void readServiceUuids(byte[] record, int data, int end, int width) {
        for (int offset = data; end - offset >= width; offset += width) {
            serviceUuids.add(readUuid(record, offset, width));
        }
    }

    private void readServiceData(byte[] record, int data, int end, int width) {
        if (end - data >= width) {
            serviceData.add(new ServiceData(
                    readUuid(record, data, width), Arrays.copyOfRange(record, data + width, end)));
        }
    }

    private static String readUuid(byte[] bytes, int offset, int width) {
        StringBuilder uuid = new StringBuilder(32);
        for (int i = offset + width - 1; i >= offset; i--) {
            appendHex(uuid, bytes[i]);
        }
        if (width == 4) {
            uuid.append("00001000800000805f9b34fb");
        }
        return uuid.toString();
    }

    static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            appendHex(result, value);
        }
        return result.toString();
    }

    private static void appendHex(StringBuilder result, byte value) {
        result.append(HEX[(value & 0xff) >>> 4]).append(HEX[value & 0x0f]);
    }
}
