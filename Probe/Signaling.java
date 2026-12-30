// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1probe;

import java.util.Base64;

/** Matches the receiver's Basic and Detail wire representation in HDTVMateSignaling.swift. */
public final class Signaling {
    private final byte[] basic = new byte[25];
    private int bit;

    private void put(int value, int width) {
        for (int shift = width - 1; shift >= 0; shift--, bit++) {
            basic[bit / 8] |= ((value >>> shift) & 1) << (7 - bit % 8);
        }
    }

    public static boolean valid(byte[] data) {
        if (data.length < 4) return false;
        int crc = -1;
        for (int i = 0; i < data.length - 4; i++) {
            crc ^= (data[i] & 255) << 24;
            for (int j = 0; j < 8; j++) crc = (crc << 1) ^ (crc < 0 ? 0x00210801 : 0);
        }
        int transmitted = 0;
        for (int i = data.length - 4; i < data.length; i++) transmitted = (transmitted << 8) | (data[i] & 255);
        return crc == transmitted;
    }

    public static byte[] basicData(byte[] registers) {
        if (registers.length != 29) return null;
        Signaling b = new Signaling();
        b.put(registers[0], 8);
        b.put(registers[1], 3);
        int start = (registers[1] & 1) == 0 ? 2 : 5;
        b.put(registers[start], 8);
        b.put(registers[start + 1], 8);
        b.put(registers[start + 2], 7);
        for (int i = 8; i < 29; i++) b.put(registers[i], i == 18 ? 6 : 8);
        if (b.bit != 200 || !valid(b.basic)) return null;
        return b.basic;
    }

    public static String preamble(byte[] registers, byte[] detail) {
        byte[] basic = basicData(registers);
        if (basic == null || !valid(detail)) return null;
        // L1 Detail size is 13 bits starting at bit 50 in L1 Basic.
        int size = ((basic[6] & 63) << 7) | ((basic[7] & 255) >>> 1);
        if (size != detail.length) return null;
        byte[] wire = new byte[25 + size];
        System.arraycopy(basic, 0, wire, 0, 25);
        System.arraycopy(detail, 0, wire, 25, size);
        return Base64.getEncoder().encodeToString(wire);
    }
}
