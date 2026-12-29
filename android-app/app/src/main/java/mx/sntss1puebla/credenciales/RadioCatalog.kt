package mx.sntss1puebla.credenciales

import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import android.net.Uri
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** The car receives the public listening catalog, without administrative records. */
internal object RadioCatalog {
    data class Fact(val id: String, val text: String)
    data class Program(val songs: List<MediaItem>, val commercials: List<MediaItem>, val intervalMinutes: Int, val facts: List<Fact>,
                       val fresh: Boolean = true, val offline: Boolean = false)
    const val ORIGIN = "https://sntss1puebla.com"
    const val ROOT_ID = "radio-root"
    const val SONGS_ID = "radio-songs"
    private val snapshotLock = Any()

    fun loadSongs(preferredQuality: Int? = null): List<MediaItem> = loadProgram(preferredQuality).songs

    fun loadProgram(preferredQuality: Int? = null, context: Context? = null, preferCachedAudio: Boolean = true): Program {
        val connection = (URL("$ORIGIN/api/radio/catalog").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5_000
            readTimeout = 7_000
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/json")
        }
        return try {
            val snapshot = context?.let { java.io.File(it.noBackupFilesDir, "radio-catalog.json") }
            val connectivity = context?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val offline = context != null && connectivity?.let { it.getNetworkCapabilities(it.activeNetwork) }
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) != true
            var freshCatalog = false
            val body = try {
                if (offline) throw java.io.IOException("Offline catalog")
                if (connection.responseCode != HttpURLConnection.HTTP_OK) throw java.io.IOException("Radio catalog unavailable")
                val downloaded = connection.inputStream.bufferedReader().use { it.readTextLimited(8_000_000) }
                // A 200 with an error object or empty listing is not a usable offline snapshot.
                val tracks = JSONObject(downloaded).getJSONArray("tracks")
                require((0 until minOf(tracks.length(), 2_000)).any { index ->
                    val track = tracks.optJSONObject(index) ?: return@any false
                    track.optInt("id") > 0 && track.optString("title").isNotBlank()
                }) { "Radio catalog has no usable tracks" }
                synchronized(snapshotLock) { snapshot?.let { file ->
                    val atomic = android.util.AtomicFile(file)
                    var output: java.io.FileOutputStream? = null
                    try { output = atomic.startWrite(); output.write(downloaded.toByteArray(Charsets.UTF_8)); atomic.finishWrite(output) }
                    catch (_: Exception) { atomic.failWrite(output) }
                } }
                freshCatalog = true
                downloaded
            } catch (error: Exception) {
                synchronized(snapshotLock) {
                    snapshot?.takeIf { it.exists() && it.length() <= 8_000_000 }?.let {
                        android.util.AtomicFile(it).openRead().bufferedReader().use { reader -> reader.readTextLimited(8_000_000) }
                    }
                } ?: throw error
            }
            val data = JSONObject(body)
            fun playlist(key: String, commercial: Boolean): List<MediaItem> {
              val tracks = data.optJSONArray(key) ?: return emptyList()
              return buildList {
                for (index in 0 until minOf(tracks.length(), 2_000)) {
                    val track = tracks.optJSONObject(index) ?: continue
                    val id = track.optInt("id")
                    val title = track.optString("title").trim()
                    if (id <= 0 || title.isEmpty()) continue
                    val qualities = track.optJSONArray("availableQualities")
                    val available = (0 until (qualities?.length() ?: 0)).mapNotNull { qualities?.optInt(it) }.toSet() + 320
                    val selected = preferredQuality?.takeIf { it in available }
                        ?: available.sorted().lastOrNull { it <= 192 } ?: 320
                    val preferred = if (selected == 320) "" else "?quality=$selected"
                    val cover = if (commercial) null else track.optString("coverUrl").takeIf { it.startsWith("/api/radio/cover/") }
                    val mediaId = "${if (commercial) "commercial" else "song"}:$id"
                    val reportedArtist = track.optString("artist")
                    val artist = reportedArtist.ifBlank { "Radio Sindical" }
                    val youtubeDisabled = !commercial && track.opt(RadioYoutubePilot.CATALOG_DISABLED) == true
                    // Remote associations come only from this fresh, canonical HTTPS catalog, not its offline snapshot.
                    val verifiedVideo = if (!commercial && freshCatalog) RadioYoutubePilot.verified(
                        mediaId, title, reportedArtist,
                        track.opt(RadioYoutubePilot.CATALOG_VIDEO_ID) as? String,
                        track.opt(RadioYoutubePilot.CATALOG_VIDEO_VERSION) as? String, youtubeDisabled)
                        else null
                    val item = MediaItem.Builder()
                        .setMediaId(mediaId)
                        .setUri("$ORIGIN/api/radio/${if (commercial) "commercial" else "audio"}/$id${if (commercial) "" else preferred}")
                        .setMimeType(MimeTypes.AUDIO_MPEG)
                        .setMediaMetadata(MediaMetadata.Builder()
                            .setExtras(android.os.Bundle().apply {
                                putLong("uploadedAtEpoch", track.optLong("uploadedAtEpoch", 0L).coerceAtLeast(0L))
                                if (!commercial) putIntArray(RadioAudioCache.AVAILABLE_QUALITIES, available.toIntArray())
                                if (youtubeDisabled) putBoolean(RadioYoutubePilot.CATALOG_DISABLED, true)
                                if (verifiedVideo != null) {
                                    putString(RadioYoutubePilot.CATALOG_VIDEO_ID, verifiedVideo.youtubeId())
                                    putString(RadioYoutubePilot.CATALOG_VIDEO_VERSION, verifiedVideo.version())
                                }
                            })
                            .setTitle(if (commercial) "Comercial · $title" else title)
                            .setArtist(artist)
                            .setGenre(track.optString("genre"))
                            .setAlbumTitle(track.optString("album").ifBlank { "Radio Sindical · SNTSS Sección I Puebla" })
                            .setAlbumArtist("Radio Sindical · SNTSS Sección I Puebla")
                            .setArtworkUri(cover?.let { RadioArtworkProvider.uri(id) }
                                ?: Uri.parse("android.resource://mx.sntss1puebla.credenciales/drawable/ic_radio"))
                            .setIsPlayable(true)
                            .setIsBrowsable(false)
                            .build())
                        .build().let { candidate -> if (context != null && preferCachedAudio) RadioAudioCache.preferCached(context, candidate) else candidate }
                    if (!offline || (preferCachedAudio && context != null && item.localConfiguration?.customCacheKey?.let { RadioAudioCache.complete(context, it) } == true)) add(item)
                }
              }
            }
            val facts = data.optJSONArray("facts")
            Program(playlist("tracks", false), playlist("commercials", true),
                data.optInt("commercialIntervalMinutes").coerceIn(0, 180),
                (0 until minOf(facts?.length() ?: 0, 500)).mapNotNull { index ->
                    val fact = facts?.optJSONObject(index) ?: return@mapNotNull null
                    val id = fact.optString("id").take(100)
                    val words = fact.optString("text").take(500)
                    if (id.isEmpty() || words.isEmpty()) null else Fact(id, words)
                }, fresh = freshCatalog, offline = offline)
        } finally {
            connection.disconnect()
        }
    }

    fun youtubeFor(item: MediaItem): RadioYoutubePilot.Video? {
        val metadata = item.mediaMetadata
        val extras = metadata.extras
        return RadioYoutubePilot.verified(item.mediaId, metadata.title?.toString(), metadata.artist?.toString(),
            extras?.getString(RadioYoutubePilot.CATALOG_VIDEO_ID),
            extras?.getString(RadioYoutubePilot.CATALOG_VIDEO_VERSION),
            extras?.getBoolean(RadioYoutubePilot.CATALOG_DISABLED) == true)
    }

    fun qualityFor(context: Context): Int {
        val prefs = context.getSharedPreferences("radio", Context.MODE_PRIVATE)
        val manual = prefs.getInt("quality", 0)
        if (manual in setOf(96, 192, 320)) return manual
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = manager.getNetworkCapabilities(manager.activeNetwork)
        val wifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val down = caps?.linkDownstreamBandwidthKbps ?: 0
        return when {
            !wifi && down in 1..1999 -> 96
            down in 1..5999 -> 192
            else -> 320
        }
    }

    private fun java.io.Reader.readTextLimited(limit: Int): String {
        val body = StringBuilder()
        val buffer = CharArray(4096)
        while (body.length <= limit) {
            val count = read(buffer, 0, minOf(buffer.size, limit + 1 - body.length))
            if (count < 0) return body.toString()
            body.append(buffer, 0, count)
        }
        throw IllegalArgumentException("Radio catalog exceeds permitted size")
    }

    fun rootItem(): MediaItem = MediaItem.Builder()
        .setMediaId(ROOT_ID)
        .setMediaMetadata(MediaMetadata.Builder()
            .setTitle("Radio Sindical")
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .build())
        .build()

    fun songsFolder(): MediaItem = MediaItem.Builder()
        .setMediaId(SONGS_ID)
        .setMediaMetadata(MediaMetadata.Builder()
            .setTitle("Biblioteca musical")
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .build())
        .build()
}
