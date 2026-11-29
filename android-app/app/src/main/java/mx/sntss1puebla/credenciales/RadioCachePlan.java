package mx.sntss1puebla.credenciales;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class RadioCachePlan {
    static final long MIB = 1024L * 1024L;
    static final long CAPACITY = 10L * 1024L * MIB;
    static final long TARGET = CAPACITY - 16L * MIB;
    static final long DEVICE_RESERVE = 256L * MIB;
    private static final Pattern TOTAL = Pattern.compile("bytes 0-0/([0-9]+)");

    private RadioCachePlan() {}

    static int[] qualityOrder() { return new int[] {192, 320, 96}; }

    static boolean advertised(int quality, int[] available) {
        if (quality == 320) return true;
        if ((quality != 96 && quality != 192) || available == null) return false;
        for (int declared : available) if (declared == quality) return true;
        return false;
    }

    static long originLength(String range) {
        if (range == null) return -1;
        Matcher match = TOTAL.matcher(range.trim());
        if (!match.matches()) return -1;
        try {
            long size = Long.parseLong(match.group(1));
            return size > 0 && size <= CAPACITY ? size : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    static boolean canStart(long cacheBytes, long deviceFree) {
        return cacheBytes < TARGET && deviceFree > DEVICE_RESERVE;
    }

    static boolean fits(long length, long present, long cacheBytes, long deviceFree) {
        if (!canStart(cacheBytes, deviceFree) || length <= 0 || present < 0 || present > length) return false;
        long remaining = length - present;
        return remaining <= CAPACITY - cacheBytes && remaining <= deviceFree - DEVICE_RESERVE;
    }
}
