package mx.sntss1puebla.credenciales

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import androidx.work.*
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadataMutations
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Prefetch only over validated, unmetered Wi-Fi; playback may still stream on mobile. */
class RadioCacheWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    @Volatile private var writer: CacheWriter? = null

    companion object {
        private val running = AtomicBoolean(false)
        private fun activeWifi(context: Context): Network? {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = manager.activeNetwork ?: return null
            val caps = manager.getNetworkCapabilities(network) ?: return null
            return network.takeIf {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            }
        }
        fun wifiAllowed(context: Context): Boolean = activeWifi(context) != null

        fun schedule(context: Context) {
            val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED)
                .setRequiresStorageNotLow(true).build()
            val manager = WorkManager.getInstance(context.applicationContext)
            manager.enqueueUniquePeriodicWork("radio-wifi-cache-periodic", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<RadioCacheWorker>(15, TimeUnit.MINUTES).setConstraints(constraints).setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS).build())
            manager.enqueueUniqueWork("radio-wifi-cache-now", ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<RadioCacheWorker>().setConstraints(constraints).setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS).build())
        }
    }

    override fun doWork(): Result {
        val context = applicationContext
        val wifi = activeWifi(context) ?: return Result.success()
        if (!running.compareAndSet(false, true)) return Result.success()
        val deadline = SystemClock.elapsedRealtime() + TimeUnit.MINUTES.toMillis(8)
        fun online() = !isStopped && activeWifi(context) == wifi
        fun inWindow() = online() && SystemClock.elapsedRealtime() < deadline
        return try {
            val cache = RadioAudioCache.get(context)
            val disk = context.noBackupFilesDir
            if (!RadioCachePlan.canStart(cache.cacheSpace, disk.usableSpace)) return Result.success()
            // Keep the existing 192 kbps coverage. Then add original audio for the same catalogue,
            // without turning a cached 192 kbps copy back into a 192 kbps request on the second pass.
            val songs = RadioPreferences.order(context, RadioCatalog.loadProgram(192, context, preferCachedAudio = false).songs)
            val factory = CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(
                DefaultHttpDataSource.Factory().setConnectTimeoutMs(10_000).setReadTimeoutMs(15_000))
            var failed = false
            passes@ for (original in listOf(false, true)) {
                for (song in songs) {
                    if (!inWindow() || !RadioCachePlan.canStart(cache.cacheSpace, disk.usableSpace)) break@passes
                    val selected = if (original) 320 else
                        song.localConfiguration?.uri?.getQueryParameter("quality")?.toIntOrNull() ?: 320
                    if (original && song.localConfiguration?.uri?.getQueryParameter("quality") == null) continue
                    val config = RadioAudioCache.exactQuality(song, selected).localConfiguration ?: continue
                    val key = config.customCacheKey ?: continue
                    if (RadioAudioCache.complete(context, key)) continue
                    try {
                        val total = remoteLength(wifi, config.uri.toString())
                        if (!inWindow()) break@passes
                        if (total <= 0) {
                            failed = true
                            continue
                        }
                        val present = cache.getCachedBytes(key, 0, total)
                        if (!RadioCachePlan.fits(total, present, cache.cacheSpace, disk.usableSpace)) continue
                        if (present < total) {
                            // Open a bounded Range. The server sends only a short slice for an
                            // open-ended Range; that slice must never be treated as the whole file.
                            val spec = DataSpec.Builder().setUri(config.uri).setKey(key).setLength(total).build()
                            val task = CacheWriter(factory.createDataSource(), spec, null) { _, _, _ ->
                                if (!inWindow() || disk.usableSpace <= RadioCachePlan.DEVICE_RESERVE) writer?.cancel()
                            }
                            writer = task
                            try {
                                if (!inWindow()) break@passes
                                task.cache()
                            } finally {
                                writer = null
                            }
                        }
                        if (cache.isCached(key, 0, total)) {
                            val metadata = ContentMetadataMutations()
                            ContentMetadataMutations.setContentLength(metadata, total)
                            cache.applyContentMetadataMutations(key, metadata)
                        } else {
                            failed = true
                        }
                    } catch (_: Exception) {
                        if (!inWindow()) break@passes
                        failed = true
                    }
                }
            }
            if (online() && (failed || !inWindow())) Result.retry() else Result.success()
        } catch (_: Exception) {
            if (online()) Result.retry() else Result.success()
        } finally {
            running.set(false)
        }
    }

    private fun remoteLength(wifi: Network, uri: String): Long {
        val connection = (wifi.openConnection(URL(uri)) as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5_000
            readTimeout = 7_000
            instanceFollowRedirects = false
            setRequestProperty("Range", "bytes=0-0")
            setRequestProperty("Accept-Encoding", "identity")
        }
        return try {
            if (connection.responseCode != HttpURLConnection.HTTP_PARTIAL) -1L
            else RadioCachePlan.originLength(connection.getHeaderField("Content-Range"))
        } finally {
            connection.disconnect()
        }
    }

    override fun onStopped() { writer?.cancel(); super.onStopped() }
}
