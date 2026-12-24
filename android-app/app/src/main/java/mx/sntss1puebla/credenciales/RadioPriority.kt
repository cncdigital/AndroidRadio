package mx.sntss1puebla.credenciales

import kotlin.random.Random

/** One slot per song. Only break a tie at the minimum when the library has different counts. */
internal object RadioPriority {
    fun <T> order(items: List<T>, previous: String?, id: (T) -> String,
        listens: (T) -> Int, preference: (T) -> Int, random: Random = Random.Default,
        forceMix: Boolean = false, keepTieOrder: Boolean = false): List<T> {
        val unique = items.distinctBy(id)
        if (unique.size < 2) return unique
        val counts = unique.map { listens(it).coerceAtLeast(0) }
        val minimum = counts.minOrNull()!!
        val hasSpread = counts.any { it != minimum }
        val tiers = unique.indices.map { i ->
            if (hasSpread && counts[i] == minimum) 0 else preference(unique[i]).coerceIn(1, 4)
        }
        // A stable sort after Fisher-Yates leaves each tier uniformly shuffled.
        val base = if (keepTieOrder) unique.indices.toList() else unique.indices.shuffled(random)
        val indices = base.sortedBy { tiers[it] }.toMutableList()
        if (id(unique[indices.first()]) == previous) {
            // A real last-played song should not immediately repeat across rounds.
            java.util.Collections.swap(indices, 0, 1)
        }
        if (forceMix && indices.indices.all { indices[it] == it }) {
            val pair = (1 until indices.size).firstOrNull { i ->
                tiers[i - 1] == tiers[i] && (i != 1 || id(unique[i]) != previous)
            }
            if (pair != null) java.util.Collections.swap(indices, pair - 1, pair)
        }
        return indices.map { unique[it] }
    }
}
