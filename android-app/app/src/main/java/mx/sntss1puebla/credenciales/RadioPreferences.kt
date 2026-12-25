package mx.sntss1puebla.credenciales

import android.content.Context
import androidx.media3.common.MediaItem
import java.text.Normalizer
import java.util.Locale

/** Device-local choices; only names present in the listening catalog are offered. */
internal object RadioPreferences {
    data class Tastes(val artists: Set<String>, val genres: Set<String>, val songs: Set<String> = emptySet())
    fun frequentCapsules(context: Context): Boolean =
        context.getSharedPreferences("radio", Context.MODE_PRIVATE).getBoolean("frequent_capsules", false)

    fun saveFrequentCapsules(context: Context, enabled: Boolean) {
        context.getSharedPreferences("radio", Context.MODE_PRIVATE).edit().putBoolean("frequent_capsules", enabled).apply()
    }

    fun key(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKD)
        .replace(Regex("[\\u0300-\\u036f]"), "").trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)
    fun read(context: Context): Tastes {
        val prefs = context.getSharedPreferences("radio", Context.MODE_PRIVATE)
        return Tastes(prefs.getStringSet("favorite_artists", emptySet())!!.toSet(), prefs.getStringSet("favorite_genres", emptySet())!!.toSet(), prefs.getStringSet("favorite_songs", emptySet())!!.toSet())
    }
    fun save(context: Context, tastes: Tastes) {
        context.getSharedPreferences("radio", Context.MODE_PRIVATE).edit()
            .putStringSet("favorite_artists", tastes.artists.map(::key).toSet())
            .putStringSet("favorite_genres", tastes.genres.map(::key).toSet())
            .putStringSet("favorite_songs", tastes.songs.filter { Regex("song:[1-9][0-9]{0,12}").matches(it) }.toSet()).apply()
    }
    fun toggleSong(context: Context, id: String) {
        if (!Regex("song:[1-9][0-9]{0,12}").matches(id)) return
        setSongFavorite(context, id, !isFavorite(context, id))
    }
    fun setSongFavorite(context: Context, id: String, favorite: Boolean): Boolean {
        if (!Regex("song:[1-9][0-9]{0,12}").matches(id)) return false
        val tastes = read(context)
        val songs = tastes.songs.toMutableSet()
        val changed = if (favorite) songs.add(id) else songs.remove(id)
        if (changed) save(context, tastes.copy(songs = songs))
        return changed
    }
    fun isFavorite(context: Context, id: String): Boolean = context.getSharedPreferences("radio",Context.MODE_PRIVATE).getStringSet("favorite_songs",emptySet())!!.contains(id)
    fun reset(context: Context) {
        context.getSharedPreferences("radio", Context.MODE_PRIVATE).edit()
            .remove("favorite_artists").remove("favorite_genres").remove("favorite_songs").apply()
    }
    fun order(context: Context, songs: List<MediaItem>, previousId: String? = null,
              forceMix: Boolean = false, completingId: String? = null,
              keepTieOrder: Boolean = false): List<MediaItem> {
        val tastes = read(context)
        val counts = context.getSharedPreferences("radio_listens", Context.MODE_PRIVATE).all
        return RadioPriority.order(songs, previousId, { it.mediaId }, { song ->
            val count = (counts[song.mediaId] as? Int)?.coerceAtLeast(0) ?: 0
            if (song.mediaId == completingId && count < Int.MAX_VALUE) count + 1 else count
        }, { song ->
            when {
                song.mediaId in tastes.songs -> 1
                key(song.mediaMetadata.artist?.toString().orEmpty()) in tastes.artists -> 2
                key(song.mediaMetadata.genre?.toString().orEmpty()) in tastes.genres -> 3
                else -> 4
            }
        }, forceMix = forceMix, keepTieOrder = keepTieOrder)
    }

    fun lastCompleted(context: Context): String? =
        context.getSharedPreferences("radio", Context.MODE_PRIVATE).getString("last_completed_song", null)

    fun recordCompleted(context: Context, id: String) {
        if (!Regex("song:[1-9][0-9]{0,12}").matches(id)) return
        context.getSharedPreferences("radio", Context.MODE_PRIVATE).edit().putString("last_completed_song", id).apply()
        val history = context.getSharedPreferences("radio_listens", Context.MODE_PRIVATE)
        val count = history.getInt(id, 0).coerceAtLeast(0)
        history.edit().putInt(id, if (count == Int.MAX_VALUE) count else count + 1).apply()
    }
}
