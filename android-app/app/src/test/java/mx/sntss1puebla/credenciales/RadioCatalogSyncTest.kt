package mx.sntss1puebla.credenciales

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class RadioCatalogSyncTest {
    @Test fun syncRegressions() = RadioCatalogSyncChecks.main(emptyArray())

    @Test fun commercialPreservesThePlannedSongAndAllFivePriorityTiers() {
        val expected = listOf("song:rare", "song:favorite", "song:artist", "song:genre", "song:other")
        val planned = "song:planned"
        val ad = "commercial:1"
        val queue = listOf("song:past", ad, planned, "song:other", "commercial:2", "song:genre")
        val catalog = expected.reversed() + listOf("song:past", planned, "song:rare")
        repeat(100) { seed ->
            val tail = RadioCatalogSync.changedTail(queue, 1, catalog, { it }) { music ->
                RadioPriority.order(music, null, { it }, { if (it == "song:rare") 0 else 8 },
                    { expected.indexOf(it).coerceAtLeast(1) }, Random(seed))
            }
            assertEquals(listOf(planned, expected.first(), "commercial:2") + expected.drop(1), tail)
        }
    }
}
