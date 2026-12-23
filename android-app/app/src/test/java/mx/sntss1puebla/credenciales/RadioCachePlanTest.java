package mx.sntss1puebla.credenciales;

import org.junit.Test;
import static org.junit.Assert.*;

public class RadioCachePlanTest {
    private static final long MIB = RadioCachePlan.MIB;
    private static final long GIB = 1024L * MIB;

    @Test public void prioritizesCoverageThenOriginalThenSmallVariantWithoutInventingAvailability() {
        assertArrayEquals(new int[] {192, 320, 96}, RadioCachePlan.qualityOrder());
        assertFalse(RadioCachePlan.advertised(96, new int[] {192, 320}));
        assertFalse(RadioCachePlan.advertised(192, null));
        assertTrue(RadioCachePlan.advertised(320, null));
        assertTrue(RadioCachePlan.advertised(96, new int[] {96, 320}));
    }

    @Test public void fiveGiBIsNotAStop() {
        assertTrue(RadioCachePlan.canStart(5 * GIB, 6 * GIB));
        assertTrue(RadioCachePlan.fits(12 * MIB, 0, 5 * GIB, 6 * GIB));
        assertTrue(RadioCachePlan.fits(12 * MIB, 0, 9 * GIB, 2 * GIB));
    }

    @Test public void partiallyCachedTrackUsesOnlyMissingBytes() {
        assertTrue(RadioCachePlan.fits(30 * MIB, 18 * MIB, 9 * GIB, 268 * MIB));
        assertFalse(RadioCachePlan.fits(30 * MIB, 17 * MIB, 9 * GIB, 268 * MIB));
    }

    @Test public void preservesDiskReserveAndCacheCapacity() {
        assertFalse(RadioCachePlan.fits(33 * MIB, 0, 10 * GIB - 32 * MIB, 2 * GIB));
        assertFalse(RadioCachePlan.fits(1, 0, 5 * GIB, 256 * MIB));
        assertFalse(RadioCachePlan.canStart(10 * GIB - 16 * MIB, 2 * GIB));
    }

    @Test public void parsesFullLengthRatherThanOneByteResponseBody() {
        assertEquals(8912345, RadioCachePlan.originLength("bytes 0-0/8912345"));
        assertEquals(-1, RadioCachePlan.originLength("bytes 0-0/*"));
        assertEquals(-1, RadioCachePlan.originLength("bytes 0-511/1000"));
        assertEquals(-1, RadioCachePlan.originLength("bytes 0-0/999999999999999999999999"));
        assertEquals(-1, RadioCachePlan.originLength(null));
    }

    @Test public void rejectsInvalidSizeOrCachedCount() {
        assertFalse(RadioCachePlan.fits(-1, 0, 5 * GIB, 2 * GIB));
        assertFalse(RadioCachePlan.fits(1, 2, 5 * GIB, 2 * GIB));
        assertFalse(RadioCachePlan.fits(1, -1, 5 * GIB, 2 * GIB));
    }
}
