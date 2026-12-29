package mx.sntss1puebla.credenciales

import android.app.PendingIntent
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import java.io.File
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Keep the live item, its position and any unchanged preloaded prefix in Media3. */
internal fun refreshRadioQueue(player: Player, catalog: List<MediaItem>,
                               rank: (List<MediaItem>) -> List<MediaItem>): Boolean {
    val index = player.currentMediaItemIndex
    val queue = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
    val tail = RadioCatalogSync.changedTail(queue, index, catalog, { it.mediaId }) { rank(it) }
        ?: return false
    val start = index + 1
    var skip = 0
    while (skip < tail.size && start + skip < queue.size && queue[start + skip] == tail[skip]) skip++
    player.replaceMediaItems(start + skip, queue.size, tail.subList(skip, tail.size))
    return true
}

/** Exposes the authorized portal library to Android Auto's driver-safe media UI. */
@androidx.annotation.OptIn(UnstableApi::class)
class RadioPlaybackService : MediaLibraryService() {
    companion object {
        const val ACTION_RECHECK_AUDIO = "mx.sntss1puebla.credenciales.action.RECHECK_AUDIO"
        const val ACTION_UPDATE_AUDIO = "mx.sntss1puebla.credenciales.action.UPDATE_AUDIO"
        const val ACTION_SET_KARAOKE = "mx.sntss1puebla.credenciales.action.SET_KARAOKE"
        const val ACTION_CLOSE_RADIO = "mx.sntss1puebla.credenciales.action.CLOSE_RADIO"
        const val ACTION_UPDATE_TASTES = "mx.sntss1puebla.credenciales.action.UPDATE_TASTES"
        const val ACTION_NETWORK_WARNING = "mx.sntss1puebla.credenciales.action.NETWORK_WARNING"
        private const val CAPSULE_START_LIMIT_MS = 5_000L
        private const val RADIO_VOICE_NORMALIZED_VOLUME = 1f // ganancia unitaria; no es una medida acústica
    }

    @Volatile private var closed = false
    private var audioRouteRegistered = false
    private val catalogExecutor = Executors.newSingleThreadExecutor()
    private val songsLoadingLock = Any()
    @Volatile private var songsLoading: ListenableFuture<List<MediaItem>>? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    // Only a validated, timely capsule needs a second player. Retry on a later
    // capsule if the device cannot allocate one, keeping the music session alive.
    private var voicePlayer: ExoPlayer? = null
    private val karaokeProcessor = KaraokeAudioProcessor()
    private var karaokeActive = false
    private val audioEffects = RadioAudioEffectsController(onChanged = { applyMusicVolume(); publishAudioState() })
    private var audioSettings = RadioAudioSettings()
    @androidx.annotation.OptIn(UnstableApi::class)
    private val audioSessionListener = object : AnalyticsListener {
        override fun onAudioSessionIdChanged(eventTime: AnalyticsListener.EventTime, audioSessionId: Int) {
            if (closed || !::player.isInitialized || player.audioSessionId != audioSessionId) return
            audioEffects.bind(audioSessionId)
            applyAudioEffects()
        }
    }
    private val audioRouteCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refreshAudioRoute()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = refreshAudioRoute()
    }
    @androidx.annotation.OptIn(UnstableApi::class)
    private fun refreshAudioRoute() {
        if (closed || !::player.isInitialized) return
        audioEffects.bind(player.audioSessionId, force = true)
        applyAudioEffects()
    }
    private fun isMusicSong() = ::player.isInitialized && player.currentMediaItem?.mediaId?.startsWith("song:") == true
    private fun applyMusicVolume(withMargin: Boolean = audioEffects.hasActiveEffect()) {
        if (::player.isInitialized) player.volume = radioMusicVolume(withMargin, capsulePlayback.isAudible)
    }
    private fun applyAudioEffects() {
        if (closed || !::player.isInitialized) return
        // Lower level before enabling boosts, then restore unity if nothing is supported.
        val song = isMusicSong()
        val genre = player.currentMediaItem?.mediaMetadata?.genre?.toString()
        val requested = song && RadioAudioEffectKind.entries.any { audioSettings.requested(it) }
        applyMusicVolume(radioAudioNeedsMarginBeforeChange(requested, audioEffects.hasActiveEffect()))
        audioEffects.apply(audioSettings, song, karaokeActive, genre)
        applyMusicVolume()
        publishAudioState()
    }
    private fun publishAudioState() {
        if (closed || !::librarySession.isInitialized) return
        val extras = Bundle(librarySession.sessionExtras)
        extras.putBoolean("radio.karaoke.active", karaokeActive)
        extras.putBoolean("radio.audio.enabled", audioSettings.enabled)
        if (audioSettings.eqMode == RadioManualEq.Mode.INTELLIGENT && isMusicSong()) {
            val eq = audioSettings.equalizerTuning(player.currentMediaItem?.mediaMetadata?.genre?.toString(), karaokeActive).profile()
            extras.putString("radio.audio.eq.profile", eq.label)
        } else extras.remove("radio.audio.eq.profile")
        RadioAudioEffectKind.entries.forEach { extras.putString("radio.audio.${it.name}", audioEffects.state(it).name) }
        librarySession.setSessionExtras(extras)
    }
    private val capsulePlayback = RadioCapsulePlayback()
    private val capsuleExecutor = Executors.newSingleThreadExecutor()
    private var capsuleDownload: Future<*>? = null
    private var localCapsuleFile: File? = null
    private var localCapsuleMetadata: RadioCapsuleHistory.Entry? = null
    private val capsuleHistory = RadioCapsuleHistory()
    private val capsuleCadence = RadioCapsuleCadence()
    private var elapsedMusicMs = 0L
    private var lastSongPositionMs = 0L
    private var commercials: List<MediaItem> = emptyList()
    private var intervalMinutes = 0
    private var commercialIndex = 0
    private var tastesPending = false
    private var lastMediaId: String? = null
    @Volatile private var catalogLoadedAt: Long? = null
    private var announcedIds: Set<String> = emptySet()
    private var networkMonitor: ConnectivityManager? = null
    private var reconnect = RadioCatalogSync.Reconnect(false)
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            validationChanged(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        }

        override fun onLost(network: Network) {
            validationChanged(false)
        }
    }

    private fun validationChanged(validated: Boolean) {
        if (closed) return
        val refresh = synchronized(songsLoadingLock) {
            reconnect.networkChanged(validated, songsLoading != null)
        }
        if (refresh) loadSongsIfNeeded(refresh = true)
    }

    private fun observeNetwork() {
        try {
            val manager = getSystemService(ConnectivityManager::class.java) ?: return
            val caps = manager.getNetworkCapabilities(manager.activeNetwork)
            synchronized(songsLoadingLock) {
                reconnect = RadioCatalogSync.Reconnect(
                    caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
            }
            manager.registerDefaultNetworkCallback(networkCallback, mainHandler)
            networkMonitor = manager
        } catch (error: RuntimeException) {
            Log.w("RadioPlayback", "Se mantiene la actualización periódica del catálogo", error)
        }
    }

    private val catalogRefresh = object : Runnable {
        override fun run() {
            if (player.mediaItemCount > 0) loadSongsIfNeeded(refresh = true)
            mainHandler.postDelayed(this, 60_000)
        }
    }
    private val positionRefresh = object : Runnable {
        override fun run() {
            if (::player.isInitialized && player.isPlaying && player.currentMediaItem?.mediaId?.startsWith("song:") == true)
                lastSongPositionMs = player.currentPosition
            audioEffects.validateActiveEffects()
            mainHandler.postDelayed(this, 1_000)
        }
    }
    private var lastNetworkWarningAt = 0L
    private val networkProbe = object : Runnable {
        override fun run() {
            if (::player.isInitialized && player.isPlaying) {
                catalogExecutor.execute {
                    if (!closed && probeConnectionIsSlow()) mainHandler.post { announceConnectionWarning() }
                }
            }
            mainHandler.postDelayed(this, 30_000)
        }
    }
    @Volatile private var songs: List<MediaItem> = emptyList()
    // Independent of playback order/current item; catalog refresh can revoke a previously queued video.
    @Volatile private var reviewedYoutubeVideos: Map<String, RadioYoutubePilot.Video> = emptyMap()
    private lateinit var audioSource: DataSource.Factory
    private var cacheAvailable = false
    private lateinit var player: ExoPlayer
    private lateinit var librarySession: MediaLibrarySession
    private lateinit var musicListener: Player.Listener

    private val youtubePauseCommand = SessionCommand(RadioYoutubePilot.PAUSE_COMMAND, Bundle.EMPTY)
    private fun reorderUpcoming(explicitShuffle: Boolean): Boolean {
        if (explicitShuffle && !RadioPlaybackActions.canShuffleUpcoming(this, player)) return false
        val start = player.currentMediaItemIndex + 1
        val end = player.mediaItemCount
        if (start !in 1 until end) return false
        val tail = (start until end).map { player.getMediaItemAt(it) }
        val ranked = RadioPreferences.order(this, tail.filter { it.mediaId.startsWith("song:") },
            player.currentMediaItem?.mediaId, forceMix = explicitShuffle)
        // Never let the generic fallback rotate across different priority tiers.
        val next = RadioQueueOrder.rankedTail(tail, ranked, { it.mediaId }, false)
        if (next == tail) return false
        player.replaceMediaItems(start, end, next)
        return true
    }

    // Repeat-all preloads slot zero. Choose it before the last song finishes,
    // anticipating its completion without writing a listen for a manual skip.
    private fun prepareNextRound() {
        val last = player.mediaItemCount - 1
        if (last < 1 || player.currentMediaItemIndex != last) return
        val current = player.currentMediaItem?.mediaId ?: return
        val queue = (0..last).map { player.getMediaItemAt(it) }
        if (queue.any { !it.mediaId.startsWith("song:") }) return
        val first = RadioPreferences.order(this, queue, current, completingId = current).first()
        val from = queue.indexOfFirst { it.mediaId == first.mediaId }
        if (from in 1 until last) player.moveMediaItem(from, 0)
    }

    private fun setKaraoke(enabled: Boolean) {
        val changed = karaokeActive != enabled
        karaokeActive = enabled
        karaokeProcessor.enabled = enabled && player.currentMediaItem?.mediaId?.startsWith("song:") == true
        if (changed && ::librarySession.isInitialized) rebuildMusicPlayer(enabled)
        if (enabled) finishAnnouncement()
        if (::librarySession.isInitialized) {
            applyAudioEffects()
            refreshButtons()
        }
    }

    private fun loadSongsIfNeeded(refresh: Boolean = false): ListenableFuture<List<MediaItem>> {
        if (closed) return Futures.immediateCancelledFuture()
        if (!refresh && songs.isNotEmpty()) return Futures.immediateFuture(songs)
        synchronized(songsLoadingLock) {
            if (closed) return Futures.immediateCancelledFuture()
            if (!refresh && songs.isNotEmpty()) return Futures.immediateFuture(songs)
            songsLoading?.let { return it }
            val loading = SettableFuture.create<List<MediaItem>>()
            songsLoading = loading
            catalogExecutor.execute {
                try {
                    if (refreshCatalog()) catalogLoadedAt = android.os.SystemClock.elapsedRealtime()
                    loading.set(songs)
                } catch (error: Exception) {
                    Log.w("RadioPlayback", "No se pudo cargar el catálogo", error)
                    if (songs.isNotEmpty()) loading.set(songs) else loading.setException(error)
                } finally {
                    val retry = synchronized(songsLoadingLock) {
                        if (songsLoading === loading) songsLoading = null
                        reconnect.onRequestFinished()
                    }
                    if (retry && !closed) mainHandler.post {
                        if (!closed) loadSongsIfNeeded(refresh = true)
                    }
                }
            }
            return loading
        }
    }

    private fun automotiveButtons() = player.currentMediaItem?.mediaId.let { id ->
        val songId = id?.takeIf { it.startsWith("song:") }
        val canShuffle = RadioPlaybackActions.canShuffleUpcoming(this, player)
        RadioAutoControls.buttons(songId, songId != null && RadioPreferences.isFavorite(this, songId),
            canShuffle, karaokeActive)
    }

    private fun refreshButtons() {
        if (closed || !::librarySession.isInitialized) return
        // One global update also refreshes the platform PlaybackState in Media3 1.11.
        librarySession.setMediaButtonPreferences(automotiveButtons())
        updateHomeWidget()
    }

    private fun updateHomeWidget() {
        if (!closed && ::player.isInitialized) runCatching { RadioHomeWidget.publish(this, player) }
            .onFailure { Log.w("RadioPlayback", "No se pudo actualizar el widget", it) }
    }

    private fun isOwnPhoneController(session: MediaSession, controller: MediaSession.ControllerInfo): Boolean =
        controller.packageName == session.token.packageName && controller.uid == android.os.Process.myUid()

    internal val callback = object : MediaLibrarySession.Callback {
        override fun onConnectAsync(
            session: MediaSession, controller: MediaSession.ControllerInfo,
        ): ListenableFuture<MediaSession.ConnectionResult> {
            if (closed) return Futures.immediateFuture(MediaSession.ConnectionResult.reject())
            val result = MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
            if (controller.isTrusted) {
                val car = session.isAutoCompanionController(controller) || session.isAutomotiveController(controller)
                val notification = session.isMediaNotificationController(controller)
                val external = car || notification || !isOwnPhoneController(session, controller)
                if (external) result.setAvailablePlayerCommands(RadioPlaybackActions.externalCommands())
                val commands = RadioAutoControls.commands(car || notification)
                result.setAvailableSessionCommands(
                    if (external) commands else commands.buildUpon().add(youtubePauseCommand)
                        .add(RadioHomeWidget.setFavoriteCommand).build())
            }
            // Never mutate playback, the user's queue or shuffle mode on connect/reconnect.
            return Futures.immediateFuture(result.build())
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, isForPlayback: Boolean,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            // Media3 performs prepare/play. Never start audio from a metadata-only request.
            return Futures.transform(Futures.nonCancellationPropagating(loadSongsIfNeeded()), { loaded ->
                val catalog = RadioPreferences.order(this@RadioPlaybackService, requireNotNull(loaded),
                    RadioPreferences.lastCompleted(this@RadioPlaybackService))
                check(catalog.isNotEmpty()) { "Catálogo sin canciones disponibles" }
                MediaSession.MediaItemsWithStartPosition(
                    if (isForPlayback) catalog else catalog.take(1), 0, C.TIME_UNSET)
            }, MoreExecutors.directExecutor())
        }

        override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo, command: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
            if (closed || !::player.isInitialized || !::librarySession.isInitialized || librarySession !== session)
                return Futures.immediateFuture(SessionResult(SessionError.ERROR_INVALID_STATE))
            if (command.customAction == youtubePauseCommand.customAction) {
                val current = player.currentMediaItem
                val currentVideo = current?.let(RadioCatalog::youtubeFor)
                val valid = isOwnPhoneController(session, controller) &&
                    !session.isAutoCompanionController(controller) && !session.isAutomotiveController(controller) &&
                    !session.isMediaNotificationController(controller) && currentVideo != null &&
                    RadioYoutubePilot.allowsLaunch(currentVideo, reviewedYoutubeVideos[currentVideo.mediaId()],
                        args.getString(RadioYoutubePilot.SONG_ARG), args.getString(RadioYoutubePilot.VIDEO_ARG),
                        args.getString(RadioYoutubePilot.VERSION_ARG))
                if (!valid) return Futures.immediateFuture(SessionResult(androidx.media3.session.SessionError.ERROR_PERMISSION_DENIED))
                player.pause()
                finishAnnouncement() // Music position is unchanged; cancel pending/active speech before opening YouTube.
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (command.customAction == RadioHomeWidget.setFavoriteCommand.customAction) {
                val song = player.currentMediaItem?.mediaId
                if (!isOwnPhoneController(session, controller) || song == null ||
                    !song.startsWith("song:") || args.getString(RadioHomeWidget.EXPECTED_SONG) != song ||
                    !args.containsKey(RadioHomeWidget.FAVORITE))
                    return Futures.immediateFuture(SessionResult(SessionError.ERROR_PERMISSION_DENIED))
                if (RadioPreferences.setSongFavorite(this@RadioPlaybackService, song,
                    args.getBoolean(RadioHomeWidget.FAVORITE))) applyTastes()
                refreshButtons()
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (command.customAction == RadioAutoControls.favorite.customAction) {
                val song = player.currentMediaItem?.takeIf { it.mediaId.startsWith("song:") }
                    ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_INVALID_STATE))
                RadioPreferences.toggleSong(this@RadioPlaybackService, song.mediaId)
                applyTastes()
                refreshButtons()
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (command.customAction == RadioAutoControls.shuffle.customAction) {
                val changed = reorderUpcoming(explicitShuffle = true)
                return Futures.immediateFuture(SessionResult(
                    if (changed) SessionResult.RESULT_SUCCESS else SessionError.ERROR_INVALID_STATE))
            }
            if (command.customAction != RadioAutoControls.karaoke.customAction)
                return super.onCustomCommand(session, controller, command, args)
            setKaraoke(!karaokeActive)
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(LibraryResult.ofItem(RadioCatalog.rootItem(), params))

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            if (parentId == RadioCatalog.ROOT_ID)
                return Futures.immediateFuture(LibraryResult.ofItemList(listOf(RadioCatalog.songsFolder()), params))
            if (parentId != RadioCatalog.SONGS_ID || page < 0 || pageSize <= 0)
                return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))
            val result = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            // Share the cold-start request and paginate one immutable snapshot.
            val expired = catalogLoadedAt?.let { android.os.SystemClock.elapsedRealtime() - it >= 60_000L } == true
            val loaded = loadSongsIfNeeded(refresh = page == 0 && expired)
            loaded.addListener({
                try {
                    val snapshot = loaded.get()
                    val from = (page.toLong() * pageSize).coerceAtMost(snapshot.size.toLong()).toInt()
                    val to = (from.toLong() + pageSize).coerceAtMost(snapshot.size.toLong()).toInt()
                    result.set(LibraryResult.ofItemList(snapshot.subList(from, to), params))
                } catch (_: Exception) {
                    result.set(LibraryResult.ofError(SessionError.ERROR_IO))
                }
            }, MoreExecutors.directExecutor())
            return result
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val fixedItem = when (mediaId) {
                RadioCatalog.ROOT_ID -> RadioCatalog.rootItem()
                RadioCatalog.SONGS_ID -> RadioCatalog.songsFolder()
                else -> null
            }
            if (fixedItem != null) return Futures.immediateFuture(LibraryResult.ofItem(fixedItem, null))
            songs.firstOrNull { it.mediaId == mediaId }?.let {
                return Futures.immediateFuture(LibraryResult.ofItem(it, null))
            }
            val loaded = loadSongsIfNeeded()
            val result = SettableFuture.create<LibraryResult<MediaItem>>()
            loaded.addListener({
                try {
                    val item = loaded.get().firstOrNull { it.mediaId == mediaId }
                    result.set(if (item != null) LibraryResult.ofItem(item, null)
                        else LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))
                } catch (_: Exception) {
                    result.set(LibraryResult.ofError(SessionError.ERROR_IO))
                }
            }, MoreExecutors.directExecutor())
            return result
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
        ): ListenableFuture<List<MediaItem>> {
            val loaded = loadSongsIfNeeded()
            val result = SettableFuture.create<List<MediaItem>>()
            loaded.addListener({
                try {
                    val catalog = loaded.get().associateBy { it.mediaId }
                    result.set(mediaItems.mapNotNull { candidate -> catalog[candidate.mediaId] })
                } catch (error: Exception) {
                    result.setException(error)
                }
            }, MoreExecutors.directExecutor())
            return result
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            browser: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val car = mediaSession.isAutoCompanionController(browser) || mediaSession.isAutomotiveController(browser)
            val phoneStart = !car && isOwnPhoneController(mediaSession, browser) &&
                mediaItems.size > 1 && startIndex <= 0
            val loaded = Futures.nonCancellationPropagating(loadSongsIfNeeded())
            return Futures.transform(loaded, { items ->
                val catalog = requireNotNull(items)
                val resolved = RadioQueueResolver.resolve(mediaItems, startIndex, catalog)
                require(mediaItems.isEmpty() || resolved.mediaItems.isNotEmpty()) { "Selección no disponible" }
                val queue = if (phoneStart) {
                    RadioQueueResolution(RadioPreferences.order(this@RadioPlaybackService, catalog,
                        RadioPreferences.lastCompleted(this@RadioPlaybackService)), 0)
                } else if (car && resolved.mediaItems.isNotEmpty()) {
                    val selected = resolved.mediaItems[resolved.startIndex]
                    // Preserve the circular Browse order inside each priority tier.
                    val cycle = if (mediaItems.size == 1) resolved.startCycleHere().mediaItems else catalog
                    val rest = RadioPreferences.order(this@RadioPlaybackService,
                        cycle.filter { it.mediaId != selected.mediaId }, selected.mediaId, keepTieOrder = true)
                    RadioQueueResolution(listOf(selected) + rest, 0)
                } else resolved
                val index = if (queue.mediaItems.isEmpty()) C.INDEX_UNSET else queue.startIndex
                MediaSession.MediaItemsWithStartPosition(queue.mediaItems, index, startPositionMs)
            }, catalogExecutor)
        }
    }

    override fun onCreate() {
        super.onCreate()
        try {
            initializePlayback()
        } catch (error: Exception) {
            Log.e("RadioPlayback", "No se pudo iniciar la sesión de audio", error)
            closePlayback()
            stopSelf()
        }
    }

    private fun initializePlayback() {
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(false)
            .setUserAgent("SNTSS1Puebla-Radio-Android/1.0")
        val upstream = DefaultDataSource.Factory(this, httpFactory)
        audioSource = try {
            CacheDataSource.Factory()
                .setCache(RadioAudioCache.get(this))
                .setUpstreamDataSourceFactory(upstream)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                .also { cacheAvailable = true }
        } catch (error: Exception) {
            Log.w("RadioPlayback", "Caché no disponible, se usará la red", error)
            upstream
        }
        audioSettings = RadioAudioSettings.read(this)
        player = createMusicPlayer(false)
        player.addAnalyticsListener(audioSessionListener)
        try {
            getSystemService(AudioManager::class.java)?.let {
                it.registerAudioDeviceCallback(audioRouteCallback, mainHandler)
                audioRouteRegistered = true
            }
        } catch (error: RuntimeException) {
            Log.w("RadioPlayback", "No se pudo observar la salida de audio", error)
        }
        musicListener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                finishAnnouncement()
                if (karaokeActive) {
                    mainHandler.post {
                        if (karaokeActive) {
                            setKaraoke(false)
                            sendPlaybackWarning("Se restauró el audio normal porque el efecto karaoke falló. ${error.errorCodeName}")
                        }
                    }
                    return
                }
                sendPlaybackWarning("No se pudo reproducir. Pulsa Reproducir para reintentar. ${error.errorCodeName}")
                val index = player.currentMediaItemIndex
                if (player.currentMediaItem?.mediaId?.startsWith("commercial:") == true && index >= 0) {
                    player.removeMediaItem(index)
                    if (player.mediaItemCount > 0) {
                        player.prepare()
                        player.play()
                    }
                }
            }
            override fun onEvents(player: Player, events: Player.Events) {
                if (events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION))
                    refreshButtons()
                if (events.containsAny(Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_PLAY_WHEN_READY_CHANGED,
                    Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_MEDIA_METADATA_CHANGED, Player.EVENT_PLAYER_ERROR))
                    updateHomeWidget()
            }
            override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                karaokeProcessor.enabled = karaokeActive && item?.mediaId?.startsWith("song:") == true
                applyAudioEffects()
                finishAnnouncement()
                if (tastesPending && item?.mediaId?.startsWith("song:") == true) mainHandler.post { applyTastes() }
                val previous = lastMediaId
                lastMediaId = item?.mediaId
                val natural = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
                val endedSong = natural && previous?.startsWith("song:") == true
                if (endedSong) RadioPreferences.recordCompleted(this@RadioPlaybackService, previous)
                if (item?.mediaId?.startsWith("song:") == true &&
                    (natural || previous != item.mediaId)) {
                    capsuleCadence.enterSong(item.mediaId, endedSong, previous?.startsWith("commercial:") == true)
                }
                // A manual Previous from slot zero must be reversible with Next.
                if (natural && item != null && player.currentMediaItemIndex == player.mediaItemCount - 1)
                    mainHandler.post { if (!closed && player.currentMediaItem?.mediaId == item.mediaId) prepareNextRound() }
                if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || item == null) {
                    if (item?.mediaId?.startsWith("song:") == true)
                        mainHandler.post { if (player.currentMediaItem?.mediaId == item.mediaId) announceIfDue(item) }
                    return
                }
                if (previous?.startsWith("commercial:") == true) {
                    // The inserted commercial has finished; remove it from the music queue.
                    val priorIndex = player.currentMediaItemIndex - 1
                    if (priorIndex >= 0) mainHandler.post { if (priorIndex < player.mediaItemCount && player.getMediaItemAt(priorIndex).mediaId == previous) player.removeMediaItem(priorIndex) }
                    if (item.mediaId.startsWith("song:")) announceIfDue(item)
                    return
                }
                if (previous?.startsWith("song:") != true || !item.mediaId.startsWith("song:")) return
                if (player.currentMediaItemIndex == 0 && player.mediaItemCount > 1) {
                    // Repeat-all wrapped. Only shuffle the pending music, never the live item.
                    reorderUpcoming(explicitShuffle = false)
                }
                elapsedMusicMs += lastSongPositionMs.coerceAtLeast(0)
                lastSongPositionMs = 0
                if (intervalMinutes >= 5 && commercials.isNotEmpty() && elapsedMusicMs >= intervalMinutes * 60_000L) {
                    val commercial = commercials[commercialIndex % commercials.size]
                    commercialIndex += 1
                    elapsedMusicMs = 0
                    val nextIndex = player.currentMediaItemIndex
                    player.addMediaItem(nextIndex, commercial)
                    player.seekTo(nextIndex, 0)
                    return
                }
                announceIfDue(item)
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) player.currentMediaItem?.takeIf { it.mediaId.startsWith("song:") }?.let { announceIfDue(it) }
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady) finishAnnouncement()
            }
            override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                if (playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) finishAnnouncement()
            }
        }
        player.addListener(musicListener)
        val openApp = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        librarySession = MediaLibrarySession.Builder(this, player, callback)
            .setSessionActivity(openApp)
            .setMediaButtonPreferences(automotiveButtons())
            .build()
        publishAudioState()
        updateHomeWidget()
        mainHandler.post(positionRefresh)
        mainHandler.postDelayed(catalogRefresh, 60_000)
        mainHandler.postDelayed(networkProbe, 30_000)
        if (cacheAvailable) {
            try {
                RadioCacheWorker.schedule(this)
            } catch (error: Exception) {
                Log.w("RadioPlayback", "No se pudo programar la precarga", error)
            }
        }
        observeNetwork()
        // Warm the public song catalog without blocking Android Auto's connection.
        loadSongsIfNeeded()
    }

    private fun createVoicePlayer(): ExoPlayer {
        // Narration plays only a validated local file, not another streaming/cache source.
        val voicePlayer = ExoPlayer.Builder(this).build()
        try {
            voicePlayer.apply {
                setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .build(), false)
                volume = RADIO_VOICE_NORMALIZED_VOLUME
            }
            voicePlayer.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (this@RadioPlaybackService.voicePlayer === voicePlayer &&
                        state == Player.STATE_ENDED && voicePlayer.playbackState == state) finishAnnouncement()
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    val id = capsulePlayback.activeId
                    if (id == 0L || this@RadioPlaybackService.voicePlayer !== voicePlayer ||
                        voicePlayer.isPlaying != isPlaying) return
                    if (isPlaying) {
                        if (!player.playWhenReady || player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE ||
                            (capsulePlayback.waitingToStart(id) && !player.isPlaying)) {
                            finishAnnouncement()
                            return
                        }
                        if (capsulePlayback.markAudible(id)) {
                            localCapsuleMetadata?.let { capsuleHistory.recordAudible(it) }
                            applyMusicVolume()
                        }
                    } else if (capsulePlayback.isAudible) {
                        // Once the voice has begun, an interruption is terminal; never resume fragments.
                        finishAnnouncement()
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (this@RadioPlaybackService.voicePlayer === voicePlayer) finishAnnouncement()
                }
            })
            return voicePlayer
        } catch (error: RuntimeException) {
            voicePlayer.release()
            throw error
        }
    }

    private fun createMusicPlayer(withKaraoke: Boolean): ExoPlayer = RadioMusicPlayerFactory.create(
        this, DefaultMediaSourceFactory(this).setDataSourceFactory(audioSource), karaokeProcessor, withKaraoke,
    )

    /** Rebuild the optional karaoke chain; both paths retain the same passive PCM analyzer. */
    private fun rebuildMusicPlayer(withKaraoke: Boolean) {
        finishAnnouncement()
        val old = player
        val queue = (0 until old.mediaItemCount).map { old.getMediaItemAt(it) }
        val index = old.currentMediaItemIndex.coerceAtLeast(0)
        val position = old.currentPosition.coerceAtLeast(0)
        val resume = old.playWhenReady
        old.removeListener(musicListener)
        old.removeAnalyticsListener(audioSessionListener)
        audioEffects.release()
        player = createMusicPlayer(withKaraoke)
        player.addAnalyticsListener(audioSessionListener)
        player.addListener(musicListener)
        librarySession.setPlayer(player)
        old.release()
        if (queue.isNotEmpty()) {
            player.setMediaItems(queue, index.coerceAtMost(queue.lastIndex), position)
            player.prepare()
            player.playWhenReady = resume
        }
    }

    private fun sendPlaybackWarning(message: String) {
        sendBroadcast(Intent(ACTION_NETWORK_WARNING).setPackage(packageName).putExtra("message", message))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (closed || !::librarySession.isInitialized) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_CLOSE_RADIO) {
            if (::player.isInitialized) player.stop()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_RECHECK_AUDIO) refreshAudioRoute()
        if (intent?.action == ACTION_UPDATE_AUDIO) {
            audioSettings = RadioAudioSettings.read(this)
            applyAudioEffects()
        }
        if (intent?.action == ACTION_UPDATE_TASTES) { applyTastes(); refreshButtons() }
        if (intent?.action == ACTION_SET_KARAOKE) {
            setKaraoke(intent.getBooleanExtra("enabled", false))
        }
        // Forward platform media-button and foreground-service intents to Media3.
        // Otherwise Auto/Bluetooth resume and notification actions are swallowed.
        super.onStartCommand(intent, flags, startId)
        // Keep the media service eligible for restart if Android reclaims the
        // process while an active playback session is still in use.
        return START_STICKY
    }

    private fun probeConnectionIsSlow(): Boolean {
        val started = System.nanoTime()
        val connection = runCatching {
            (java.net.URL("${RadioCatalog.ORIGIN}/api/radio/catalog?probe=${System.currentTimeMillis()}").openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2_500
                readTimeout = 2_500
                setRequestProperty("Accept", "application/json")
                inputStream.use { stream -> stream.read(ByteArray(512)) }
            }
        }.getOrNull() ?: return true
        connection.disconnect()
        return (System.nanoTime() - started) / 1_000_000 > 2_500
    }

    private fun announceConnectionWarning() {
        val now = System.currentTimeMillis()
        if (closed || now - lastNetworkWarningAt < 120_000 || !::player.isInitialized || !player.isPlaying) return
        lastNetworkWarningAt = now
        val message = "Conexión lenta o inestable: la reproducción podría verse afectada."
        sendBroadcast(Intent(ACTION_NETWORK_WARNING).setPackage(packageName).putExtra("message", message))
    }

    private fun announceIfDue(item: MediaItem) {
        if (!player.playWhenReady) return
        val trackId = item.mediaId.removePrefix("song:").toIntOrNull() ?: return
        val slot = capsuleCadence.take(item.mediaId, RadioPreferences.frequentCapsules(this)) ?: return
        if (karaokeActive) return
        val url = Uri.parse("https://sntss1puebla.com/api/radio/voice").buildUpon()
            .appendQueryParameter("trackId", trackId.toString())
            .appendQueryParameter("style", capsuleCadence.style().toString())
            .appendQueryParameter("client", "android-auto")
            .appendQueryParameter("capsuleSlot", slot.query)
            .apply {
                capsuleHistory.recentIds().takeIf { it.isNotEmpty() }?.let { appendQueryParameter("recent", it) }
                capsuleHistory.recentTemplates().takeIf { it.isNotEmpty() }?.let { appendQueryParameter("templates", it) }
            }
            .build()
        finishAnnouncement()
        val id = capsulePlayback.start()
        val startedAt = System.nanoTime()
        val deadline = startedAt + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(CAPSULE_START_LIMIT_MS)
        val clipDir = File(cacheDir, "radio-capsule-playback")
        capsuleDownload = capsuleExecutor.submit {
            val clip = RadioCapsuleDownload.fetchClip(URL(url.toString()), clipDir, deadline, slot)
            val file = clip?.file()
            val metadata = clip?.metadata()
            if (Thread.currentThread().isInterrupted) {
                file?.delete()
            } else if (!mainHandler.post {
                    if (closed || !capsulePlayback.waitingToStart(id) || player.currentMediaItem?.mediaId != item.mediaId) {
                        file?.delete()
                    } else if (file == null || metadata == null || capsuleHistory.repeatsImmediate(metadata) || System.nanoTime() >= deadline || !player.isPlaying) {
                        file?.delete()
                        finishAnnouncement()
                    } else {
                        capsuleDownload = null
                        localCapsuleFile = file
                        localCapsuleMetadata = metadata
                        try {
                            val voice = voicePlayer ?: createVoicePlayer().also { voicePlayer = it }
                            if (System.nanoTime() >= deadline || !player.isPlaying) {
                                finishAnnouncement()
                                return@post
                            }
                            voice.volume = RADIO_VOICE_NORMALIZED_VOLUME
                            voice.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                            voice.prepare()
                            voice.play()
                        } catch (error: RuntimeException) {
                            Log.w("RadioPlayback", "No se pudo iniciar la cápsula", error)
                            releaseVoicePlayer()
                            finishAnnouncement()
                        }
                    }
                }) {
                file?.delete()
            }
        }
        // Keep the song at its normal level until a complete local clip starts.
        mainHandler.postDelayed({ if (capsulePlayback.waitingToStart(id)) finishAnnouncement() }, CAPSULE_START_LIMIT_MS)
    }

    private fun refreshCatalog(): Boolean {
        val program = try {
            RadioCatalog.loadProgram(RadioCatalog.qualityFor(this), this, preferCachedAudio = cacheAvailable)
        } catch (error: Exception) {
            reviewedYoutubeVideos = emptyMap()
            throw error
        }
        if (closed) return false
        reviewedYoutubeVideos = program.songs.mapNotNull { item ->
            RadioCatalog.youtubeFor(item)?.let { item.mediaId to it }
        }.toMap()
        val previousSongs = songs
        if (!RadioCatalogSync.accept(program.songs.isNotEmpty(), program.fresh, program.offline,
                previousSongs.isNotEmpty())) return false
        val existing = previousSongs.mapTo(HashSet()) { it.mediaId }
        val byId = program.songs.associateBy { it.mediaId }
        val ordered = if (existing.isEmpty() || byId.keys.any { it !in existing }) {
            RadioPreferences.order(this, byId.values.toList(), RadioPreferences.lastCompleted(this))
        } else previousSongs.mapNotNull { prior -> byId[prior.mediaId] }
        songs = ordered
        mainHandler.post {
            if (closed || songs !== ordered) return@post
            commercials = program.commercials
            intervalMinutes = program.intervalMinutes
            // Read the timeline only here. A transition or a player rebuild may have
            // occurred during the GET. Voice overlays never own this timeline.
            refreshRadioQueue(player, ordered) { music -> RadioPreferences.order(this, music) }
            if (announcedIds != byId.keys) {
                announcedIds = byId.keys.toSet()
                librarySession.notifyChildrenChanged(RadioCatalog.SONGS_ID, ordered.size, null)
            }
        }
        return program.fresh
    }

    private fun applyTastes() {
        tastesPending = player.currentMediaItem?.mediaId?.startsWith("commercial:") == true
        if (!tastesPending) {
            reorderUpcoming(explicitShuffle = false)
            prepareNextRound()
        }
    }

    private fun finishAnnouncement() {
        if (!capsulePlayback.stop()) return
        capsuleDownload?.cancel(true)
        capsuleDownload = null
        applyMusicVolume()
        try {
            voicePlayer?.stop()
            voicePlayer?.clearMediaItems()
        } catch (error: RuntimeException) {
            Log.w("RadioPlayback", "No se pudo detener la cápsula", error)
            releaseVoicePlayer()
        }
        localCapsuleFile?.delete()
        localCapsuleFile = null
        localCapsuleMetadata = null
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        if (!closed && ::librarySession.isInitialized) librarySession else null

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (closed || !::player.isInitialized) return
        if (!player.playWhenReady && capsulePlayback.activeId == 0L && player.mediaItemCount == 0) stopSelf()
    }

    private fun releaseVoicePlayer() {
        val voice = voicePlayer ?: return
        voicePlayer = null
        try {
            voice.release()
        } catch (error: RuntimeException) {
            Log.w("RadioPlayback", "No se pudo liberar el reproductor de voz", error)
        }
    }

    private fun closePlayback() {
        if (closed) return
        closed = true
        runCatching { RadioHomeWidget.publish(this, null) }
        runCatching { networkMonitor?.unregisterNetworkCallback(networkCallback) }
        networkMonitor = null
        mainHandler.removeCallbacksAndMessages(null)
        val pending = synchronized(songsLoadingLock) {
            catalogExecutor.shutdown()
            songsLoading
        }
        pending?.cancel(false)
        if (audioRouteRegistered) {
            try {
                getSystemService(AudioManager::class.java)?.unregisterAudioDeviceCallback(audioRouteCallback)
            } catch (error: RuntimeException) {
                Log.w("RadioPlayback", "No se pudo retirar el observador de audio", error)
            }
        }
        if (::player.isInitialized) {
            if (::musicListener.isInitialized) player.removeListener(musicListener)
            player.removeAnalyticsListener(audioSessionListener)
        }
        if (::player.isInitialized) finishAnnouncement()
        capsuleExecutor.shutdownNow()
        audioEffects.release()
        if (::librarySession.isInitialized) librarySession.release()
        releaseVoicePlayer()
        if (::player.isInitialized) player.release()
        // Cache is process-wide and may still be in use by WorkManager.
    }

    override fun onDestroy() {
        closePlayback()
        super.onDestroy()
    }
}
