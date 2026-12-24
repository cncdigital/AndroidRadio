package mx.sntss1puebla.credenciales

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class RadioPriorityTest {
    data class Song(val id: String, val plays: Int, val preference: Int = 4)
    private fun order(items: List<Song>, seed: Int, previous: String? = null, mix: Boolean = false) =
        RadioPriority.order(items, previous, { it.id }, { it.plays }, { it.preference }, Random(seed), mix)
            .map { it.id }

    @Test fun leastPlayedThenSongArtistGenreOthers() {
        val songs = listOf(Song("other", 1), Song("genre", 2, 3), Song("artist", 7, 2),
            Song("heart", 9, 1), Song("rare", 0), Song("heart", 9, 1))
        repeat(100) { seed ->
            assertEquals(listOf("rare","heart","artist","genre","other"), order(songs, seed))
            assertEquals(listOf("rare","heart","artist","genre","other"), order(songs.reversed(), seed, mix = true))
        }
    }

    @Test fun equalCountsUseTastesAndEachTierVariesWithoutReplacement() {
        val songs = (1..4).flatMap { listOf(Song("a$it", 0, it), Song("b$it", 0, it)) }
        val permutations = (0..99).map { order(songs, it) }
        for (tier in 1..4) {
            val offset = (tier - 1) * 2
            assertEquals(setOf("a$tier","b$tier"), permutations.map { it[offset] }.toSet())
        }
        permutations.forEach { assertEquals(songs.map { it.id }.sorted(), it.sorted()) }
    }

    @Test fun shuffleNeverRotatesAcrossTiersAndNoBoundaryRepeat() {
        val songs = listOf(Song("one", 0), Song("two", 1, 1), Song("three", 1, 1))
        repeat(50) {
            assertEquals(listOf("one","three","two"), order(songs, it, mix = true))
            assertNotEquals("one", order(songs, it, "one").first())
        }
        assertEquals(listOf("one"), order(listOf(songs.first()), 0, "one"))
        assertTrue(order(emptyList(), 1).isEmpty())
    }

    @Test fun everyMinimumCanLeadEvenWhenCountsAreNonzero() {
        val songs = listOf(Song("a", 3), Song("b", 3), Song("heart", 8, 1))
        val orders = (0..99).map { order(songs, it) }
        assertEquals(setOf("a", "b"), orders.map { it.first() }.toSet())
        assertTrue(orders.all { it.last() == "heart" })
    }

    @Test fun browseIsStableWithinTiersAndPreviewDetectsFixedOrder() {
        val heart = Song("heart", 1, 1)
        val x = Song("x", 1)
        val y = Song("y", 1)
        val rare = Song("rare", 0)
        fun stable(items: List<Song>, mix: Boolean = false) = RadioPriority.order(
            items, null, { it.id }, { it.plays }, { it.preference },
            forceMix = mix, keepTieOrder = true)
        assertEquals(listOf(rare, heart, y, x), stable(listOf(y, heart, x, rare)))
        assertEquals(listOf(rare, heart, x), stable(listOf(rare, heart, x), true))
        assertEquals(listOf(rare, heart, x, y), stable(listOf(rare, heart, y, x), true))
    }
}
