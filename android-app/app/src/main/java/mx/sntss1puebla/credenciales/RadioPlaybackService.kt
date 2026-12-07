package mx.sntss1puebla.credenciales

import android.app.PendingIntent
import android.content.Intent
import android.media.AudioManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import androidx.media3.exoplayer.analytics.AnalyticsListener
import android.os.Bundle
import androidx.media3.session.CommandButton
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import android.os.Handler
import android.os.Looper
import android.net.Uri
import java.net.URL
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.io.File

/** Exposes the authorized portal library to Android Auto's driver-safe media UI. */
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

    private val catalogExecutor = Executors.newSingleThreadExecutor()
    private val songsLoadingLock = Any()
    @Volatile private var songsLoading: ListenableFuture<List<MediaItem>>? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var voicePlayer: ExoPlayer
    private val karaokeProcessor = KaraokeAudioProcessor()
    private var karaokeActive = false
    private val audioEffects = RadioAudioEffectsController(onChanged = { applyMusicVolume(); publishAudioState() })
    private var audioSettings = RadioAudioSettings()
    @androidx.annotation.OptIn(UnstableApi::class)
    private val audioSessionListener = object : AnalyticsListener {
        override fun onAudioSessionIdChanged(eventTime: AnalyticsListener.EventTime, audioSessionId: Int) {
            if (!::player.isInitialized || player.audioSessionId != audioSessionId) return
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
        if (!::player.isInitialized) return
        audioEffects.bind(player.audioSessionId, force = true)
        applyAudioEffects()
    }
    private fun isMusicSong() = ::player.isInitialized && player.currentMediaItem?.mediaId?.startsWith("song:") == true
    private fun applyMusicVolume(withMargin: Boolean = audioEffects.hasActiveEffect()) {
        if (::player.isInitialized) player.volume = radioMusicVolume(withMargin, capsulePlayback.isAudible)
    }
    private fun applyAudioEffects() {
        if (!::player.isInitialized) return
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
        if (!::librarySession.isInitialized) return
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
    private val catalogRefresh = object : Runnable {
        override fun run() {
            if (player.mediaItemCount > 0) catalogExecutor.execute { runCatching { refreshCatalog() } }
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
                    if (probeConnectionIsSlow()) mainHandler.post { announceConnectionWarning() }
                }
            }
            mainHandler.postDelayed(this, 30_000)
        }
    }
    @Volatile private var songs: List<MediaItem> = emptyList()
    // Independent of playback order/current item; catalog refresh can revoke a previously queued video.
    @Volatile private var reviewedYoutubeVideos: Map<String, RadioYoutubePilot.Video> = emptyMap()
    private lateinit var httpFactory: DefaultHttpDataSource.Factory
    private lateinit var audioCache: SimpleCache
    private lateinit var cacheFactory: CacheDataSource.Factory
    private lateinit var player: ExoPlayer
    private lateinit var librarySession: MediaLibrarySession
    private lateinit var musicListener: Player.Listener

    private val youtubePauseCommand = SessionCommand(RadioYoutubePilot.PAUSE_COMMAND, Bundle.EMPTY)
    private val karaokeCommand = SessionCommand("radio.karaoke.toggle", Bundle.EMPTY)
    private val favoriteCommand = SessionCommand("radio.favorite.toggle", Bundle.EMPTY)
    private val shuffleCommand = SessionCommand("radio.queue.shuffle", Bundle.EMPTY)
    private fun shuffleButton() = CommandButton.Builder(CommandButton.ICON_SHUFFLE_ON)
        .setDisplayName("Aleatorio")
        .setSessionCommand(shuffleCommand)
        .setSlots(CommandButton.SLOT_OVERFLOW)
        .build()

    private fun shuffleUpcomingSongs() {
        val start = player.currentMediaItemIndex + 1
        if (start < 0 || start >= player.mediaItemCount) return
        val tail = (start until player.mediaItemCount).map { player.getMediaItemAt(it) }
        val ordered = RadioPreferences.order(this, tail.filter { it.mediaId.startsWith("song:") }, player.currentMediaItem?.mediaId).iterator()
        val reordered = tail.map { if (it.mediaId.startsWith("song:")) ordered.next() else it }
        if (reordered == tail) return
        val current = player.currentMediaItem?.takeIf { it.mediaId.startsWith("song:") }
        val orderedMusic = listOfNotNull(current) + reordered.filter { it.mediaId.startsWith("song:") }
        val included = orderedMusic.map { it.mediaId }.toSet()
        songs = orderedMusic + songs.filter { it.mediaId !in included }
        player.replaceMediaItems(start, player.mediaItemCount, reordered)
    }
    private fun karaokeButton() = CommandButton.Builder(CommandButton.ICON_SETTINGS)
        .setDisplayName(if (karaokeActive) "Apagar karaoke" else "Karaoke · reducir voz")
        .setSessionCommand(karaokeCommand)
        .setSlots(CommandButton.SLOT_OVERFLOW)
        .build()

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

    private fun loadSongsIfNeeded(): ListenableFuture<List<MediaItem>> {
        if (songs.isNotEmpty()) return Futures.immediateFuture(songs)
        synchronized(songsLoadingLock) {
            if (songs.isNotEmpty()) return Futures.immediateFuture(songs)
            songsLoading?.let { return it }
            val loading = SettableFuture.create<List<MediaItem>>()
            songsLoading = loading
            catalogExecutor.execute {
                try {
                    refreshCatalog()
                    loading.set(songs)
                } catch (error: Exception) {
                    loading.setException(error)
                } finally {
                    synchronized(songsLoadingLock) {
                        if (songsLoading === loading) songsLoading = null
                    }
                }
            }
            return loading
        }
    }

    private fun favoriteButton(): CommandButton {
        val id = player.currentMediaItem?.mediaId
        return RadioFavoriteAction.button(favoriteCommand, id, id != null && RadioPreferences.isFavorite(this, id))
    }

    private fun customButtons(): List<CommandButton> = listOf(favoriteButton(), shuffleButton(), karaokeButton())

    private fun refreshButtons() {
        if (!::librarySession.isInitialized) return
        val custom = customButtons()
        // The shared platform session must advertise real previous/next actions.
        // Do not turn those actions into custom buttons that compete with Favorites.
        librarySession.setMediaButtonPreferences(custom)
        librarySession.connectedControllers
            .filter { !librarySession.isMediaNotificationController(it) &&
                (librarySession.isAutoCompanionController(it) || librarySession.isAutomotiveController(it)) }
            .forEach { librarySession.setMediaButtonPreferences(it, automotiveButtons(custom)) }
    }

    private fun automotiveButtons(custom: List<CommandButton> = customButtons()): List<CommandButton> = listOf(
        CommandButton.Builder(CommandButton.ICON_PREVIOUS)
            .setDisplayName("Canción anterior")
            .setPlayerCommand(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .setSlots(CommandButton.SLOT_BACK)
            .build(),
        CommandButton.Builder(CommandButton.ICON_NEXT)
            .setDisplayName("Siguiente canción")
            .setPlayerCommand(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .setSlots(CommandButton.SLOT_FORWARD)
            .build(),
    ) + custom

    private fun isOwnPhoneController(controller: MediaSession.ControllerInfo): Boolean =
        controller.packageName == packageName && controller.uid == applicationInfo.uid

    internal val callback = object : MediaLibrarySession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            if (!controller.isTrusted) return super.onConnect(session, controller)
            val automotive = session.isAutoCompanionController(controller) || session.isAutomotiveController(controller)
            val notification = session.isMediaNotificationController(controller)
            // Give the phone's own controller the shuffle command while preserving its
            // normal trusted player commands. Auto/notification keep the track-only policy.
            if (!automotive && !notification) {
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                    .setAvailablePlayerCommands(MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS)
                    .setAvailableSessionCommands(MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
                        .buildUpon().add(shuffleCommand).add(favoriteCommand)
                        .apply { if (isOwnPhoneController(controller)) add(youtubePauseCommand) }.build())
                    .build()
            }
            val result = MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                .setAvailablePlayerCommands(RadioPlaybackActions.externalCommands())
                .setMediaButtonPreferences(if (notification) customButtons() else automotiveButtons())
                .setAvailableSessionCommands(MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon().add(karaokeCommand).add(shuffleCommand).add(favoriteCommand).build())
            return result.build()
        }
        override fun onPostConnect(session: MediaSession, controller: MediaSession.ControllerInfo) {
            if (controller.isTrusted && (session.isAutoCompanionController(controller) || session.isAutomotiveController(controller))) {
                // The queue is already a weighted random permutation; native shuffle
                // would discard the new-song weights and may move ad slots.
                player.shuffleModeEnabled = false
                shuffleUpcomingSongs()
                refreshButtons()
            }
        }
        override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo, command: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
            if (command.customAction == youtubePauseCommand.customAction) {
                val current = player.currentMediaItem
                val currentVideo = current?.let(RadioCatalog::youtubeFor)
                val valid = isOwnPhoneController(controller) &&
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
            if (command.customAction == favoriteCommand.customAction) {
                player.currentMediaItem?.takeIf { it.mediaId.startsWith("song:") }?.let {
                    RadioPreferences.toggleSong(this@RadioPlaybackService, it.mediaId)
                    applyTastes()
                    refreshButtons()
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (command.customAction == shuffleCommand.customAction) {
                shuffleUpcomingSongs()
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (command.customAction != karaokeCommand.customAction) return super.onCustomCommand(session, controller, command, args)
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
            catalogExecutor.execute {
                try {
                    refreshCatalog()
                    val from = (page.toLong() * pageSize).coerceAtMost(songs.size.toLong()).toInt()
                    val to = (from.toLong() + pageSize).coerceAtMost(songs.size.toLong()).toInt()
                    result.set(LibraryResult.ofItemList(songs.subList(from, to), params))
                } catch (_: Exception) {
                    result.set(LibraryResult.ofItemList(emptyList(), params))
                }
            }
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
                } catch (error: Exception) {
                    result.setException(error)
                }
            }, catalogExecutor)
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
            }, catalogExecutor)
            return result
        }

        @androidx.annotation.OptIn(UnstableApi::class)
        override fun onSetMediaItems(
            mediaSession: MediaSession,
            browser: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val loaded = loadSongsIfNeeded()
            val result = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            loaded.addListener({
                try {
                    val catalog = loaded.get()
                    val resolved = RadioQueueResolver.resolve(mediaItems, startIndex, catalog)
                    val queue = if (mediaSession.isAutoCompanionController(browser) || mediaSession.isAutomotiveController(browser)) {
                        val selected = resolved.mediaItems.getOrNull(resolved.startIndex)
                        RadioQueueResolution(listOfNotNull(selected) + RadioPreferences.order(this@RadioPlaybackService,
                            catalog.filter { it.mediaId != selected?.mediaId }, selected?.mediaId), 0)
                    } else resolved
                    result.set(MediaSession.MediaItemsWithStartPosition(queue.mediaItems, queue.startIndex, startPositionMs))
                } catch (error: Exception) {
                    result.setException(error)
                }
            }, catalogExecutor)
            return result
        }
    }

    override fun onCreate() {
        super.onCreate()
        httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(false)
            .setUserAgent("SNTSS1Puebla-Radio-Android/1.0")
        audioCache = RadioAudioCache.get(this)
        RadioCacheWorker.schedule(this)
        val upstreamFactory = DefaultDataSource.Factory(this, httpFactory)
        cacheFactory = CacheDataSource.Factory()
            .setCache(audioCache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        audioSettings = RadioAudioSettings.read(this)
        player = createMusicPlayer(false)
        player.addAnalyticsListener(audioSessionListener)
        getSystemService(AudioManager::class.java).registerAudioDeviceCallback(audioRouteCallback, mainHandler)
        // Narration plays only a validated local file, not another streaming/cache source.
        voicePlayer = ExoPlayer.Builder(this).build().apply {
                setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .build(), false)
                volume = RADIO_VOICE_NORMALIZED_VOLUME
            }
        voicePlayer.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED && voicePlayer.playbackState == state) finishAnnouncement()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                val id = capsulePlayback.activeId
                if (id == 0L || voicePlayer.isPlaying != isPlaying) return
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

            override fun onPlayerError(error: PlaybackException) = finishAnnouncement()
        })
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
            override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                karaokeProcessor.enabled = karaokeActive && item?.mediaId?.startsWith("song:") == true
                applyAudioEffects()
                finishAnnouncement()
                mainHandler.post { refreshButtons() }
                if (tastesPending && item?.mediaId?.startsWith("song:") == true) mainHandler.post { applyTastes() }
                val previous = lastMediaId
                lastMediaId = item?.mediaId
                val natural = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
                val endedSong = natural && previous?.startsWith("song:") == true
                if (endedSong && previous != null) RadioPreferences.recordCompleted(this@RadioPlaybackService, previous)
                if (item?.mediaId?.startsWith("song:") == true &&
                    (natural || previous != item.mediaId)) {
                    capsuleCadence.enterSong(item.mediaId, endedSong, previous?.startsWith("commercial:") == true)
                }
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
                if (songs.size > 1 && previous == songs.last().mediaId && item.mediaId == songs.first().mediaId) {
                    val next = RadioPreferences.order(this@RadioPlaybackService, songs, previous).toMutableList()
                    if (next.first().mediaId == previous) next.add(0, next.removeAt(1))
                    songs = listOf(item) + next.filter { it.mediaId != item.mediaId }
                    player.replaceMediaItems(player.currentMediaItemIndex + 1, player.mediaItemCount, songs.drop(1))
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
        mainHandler.post(positionRefresh)
        mainHandler.postDelayed(catalogRefresh, 60_000)
        mainHandler.postDelayed(networkProbe, 30_000)
        val openApp = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        librarySession = MediaLibrarySession.Builder(this, player, callback)
            .setSessionActivity(openApp)
            .setMediaButtonPreferences(customButtons())
            .build()
        publishAudioState()
        // Warm the public song catalog without blocking Android Auto's connection.
        loadSongsIfNeeded()
    }

    private fun createMusicPlayer(withKaraoke: Boolean): ExoPlayer = RadioMusicPlayerFactory.create(
        this, DefaultMediaSourceFactory(this).setDataSourceFactory(cacheFactory), karaokeProcessor, withKaraoke,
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
        if (now - lastNetworkWarningAt < 120_000 || !::player.isInitialized || !player.isPlaying) return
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
                    if (!capsulePlayback.waitingToStart(id) || player.currentMediaItem?.mediaId != item.mediaId) {
                        file?.delete()
                    } else if (file == null || metadata == null || capsuleHistory.repeatsImmediate(metadata) || System.nanoTime() >= deadline || !player.isPlaying) {
                        file?.delete()
                        finishAnnouncement()
                    } else {
                        capsuleDownload = null
                        localCapsuleFile = file
                        localCapsuleMetadata = metadata
                        voicePlayer.volume = RADIO_VOICE_NORMALIZED_VOLUME
                        voicePlayer.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                        voicePlayer.prepare()
                        voicePlayer.play()
                    }
                }) {
                file?.delete()
            }
        }
        // Keep the song at its normal level until a complete local clip starts.
        mainHandler.postDelayed({ if (capsulePlayback.waitingToStart(id)) finishAnnouncement() }, CAPSULE_START_LIMIT_MS)
    }

    private fun refreshCatalog() {
        val program = try {
            RadioCatalog.loadProgram(RadioCatalog.qualityFor(this), this)
        } catch (error: Exception) {
            reviewedYoutubeVideos = emptyMap()
            throw error
        }
        reviewedYoutubeVideos = program.songs.mapNotNull { item ->
            RadioCatalog.youtubeFor(item)?.let { item.mediaId to it }
        }.toMap()
        if (program.songs.isEmpty() && songs.isNotEmpty()) return
        val previousFirst = getSharedPreferences("radio", MODE_PRIVATE).getString("first", null)
        val existing = songs.map { it.mediaId }.toSet()
        val ordered = if (existing.isEmpty()) RadioPreferences.order(this, program.songs, previousFirst).let { shuffled ->
            if (shuffled.size > 1 && shuffled.first().mediaId == previousFirst)
                shuffled.toMutableList().apply { add(0, removeAt(1)) } else shuffled
        } else RadioPreferences.order(this, program.songs.filter { it.mediaId !in existing }) +
            songs.mapNotNull { prior -> program.songs.find { it.mediaId == prior.mediaId } }
        songs = ordered
        if (existing.isEmpty()) ordered.firstOrNull()?.let { getSharedPreferences("radio", MODE_PRIVATE).edit().putString("first", it.mediaId).apply() }
        mainHandler.post {
            commercials = program.commercials
            intervalMinutes = program.intervalMinutes
            if (player.mediaItemCount > 0 && player.currentMediaItem?.mediaId?.startsWith("song:") == true) {
                val current = player.currentMediaItem ?: return@post
                val currentIndex = player.currentMediaItemIndex
                val newcomers = ordered.filter { it.mediaId !in existing && it.mediaId != current.mediaId }
                val rotated = ordered.dropWhile { it.mediaId != current.mediaId }.drop(1) + ordered.takeWhile { it.mediaId != current.mediaId }
                val tail = newcomers + rotated.filter { it.mediaId in existing && it.mediaId != current.mediaId }
                player.replaceMediaItems(currentIndex + 1, player.mediaItemCount, tail)
            }
        }
    }

    private fun applyTastes() {
        val current = player.currentMediaItem
        val preferred = RadioPreferences.order(this, songs.filter { it.mediaId != current?.mediaId })
        if (current?.mediaId?.startsWith("commercial:") == true) {
            tastesPending = true
            return
        }
        tastesPending = false
        songs = if (current != null) listOfNotNull(songs.find { it.mediaId == current.mediaId }) + preferred else preferred
        if (current != null) player.replaceMediaItems(player.currentMediaItemIndex + 1, player.mediaItemCount, preferred)
    }

    private fun finishAnnouncement() {
        if (!capsulePlayback.stop()) return
        capsuleDownload?.cancel(true)
        capsuleDownload = null
        applyMusicVolume()
        voicePlayer.stop()
        voicePlayer.clearMediaItems()
        localCapsuleFile?.delete()
        localCapsuleFile = null
        localCapsuleMetadata = null
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession = librarySession

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the UI away or minimizing it must not stop the radio. The
        // explicit Cerrar app action above is the only user-requested stop.
        if (!player.playWhenReady && capsulePlayback.activeId == 0L && player.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(catalogRefresh)
        mainHandler.removeCallbacks(positionRefresh)
        mainHandler.removeCallbacks(networkProbe)
        getSystemService(AudioManager::class.java).unregisterAudioDeviceCallback(audioRouteCallback)
        player.removeAnalyticsListener(audioSessionListener)
        audioEffects.release()
        librarySession.release()
        finishAnnouncement()
        voicePlayer.release()
        player.release()
        // Cache is process-wide: WorkManager may still be writing after playback stops.
        capsuleExecutor.shutdownNow()
        catalogExecutor.shutdownNow()
        super.onDestroy()
    }
}
