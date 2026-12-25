package mx.sntss1puebla.credenciales

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import java.util.concurrent.Executors

/** Launcher widget backed by the same Media3 session as phone and Android Auto. */
@androidx.annotation.OptIn(UnstableApi::class)
class RadioHomeWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) =
        render(context, manager, ids)

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager,
        appWidgetId: Int, newOptions: Bundle) = render(context, manager, intArrayOf(appWidgetId))

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action !in actions) {
            super.onReceive(context, intent)
            return
        }
        val expectedSong = intent.getStringExtra(EXPECTED_SONG)
        // The receiver isn't exported; immutable PendingIntents are the only launcher entry points.
        val result = goAsync()
        val app = context.applicationContext
        val handler = Handler(Looper.getMainLooper())
        val future = try {
            MediaController.Builder(app, SessionToken(app,
                ComponentName(app, RadioPlaybackService::class.java))).buildAsync()
        } catch (_: Exception) {
            result.finish(); return
        }
        var finished = false
        fun finish() {
            if (finished) return
            finished = true
            try { MediaController.releaseFuture(future) } finally { result.finish() }
        }
        val deadline = Runnable { finish() }
        handler.postDelayed(deadline, 7_000)
        future.addListener({
            if (finished) return@addListener
            val controller = runCatching { future.get() }.getOrNull()
            var awaitingFavorite = false
            try {
                if (controller != null) when (action) {
                    PLAY -> if (controller.isCommandAvailable(Player.COMMAND_PLAY_PAUSE)) {
                        if (controller.playWhenReady && controller.playbackState != Player.STATE_ENDED &&
                            controller.playerError == null) controller.pause()
                        else if (controller.mediaItemCount == 0) controller.play()
                        else RadioPlaybackActions.resume(controller)
                    }
                    PREVIOUS -> if (controller.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM))
                        controller.seekToPreviousMediaItem()
                    NEXT -> if (controller.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM))
                        controller.seekToNextMediaItem()
                    LIKE, UNLIKE -> if (expectedSong != null &&
                        controller.currentMediaItem?.mediaId == expectedSong) {
                        val args = Bundle().apply {
                            putString(EXPECTED_SONG, expectedSong)
                            putBoolean(FAVORITE, action == LIKE)
                        }
                        val response = controller.sendCustomCommand(setFavoriteCommand, args)
                        awaitingFavorite = true
                        response.addListener({
                            handler.removeCallbacks(deadline)
                            finish()
                        }, ContextCompat.getMainExecutor(app))
                        return@addListener
                    }
                }
            } catch (_: Exception) {
                awaitingFavorite = false
            } finally {
                // Favorite responses have their own completion; don't drop the controller mid-command.
                if (!awaitingFavorite) {
                    handler.removeCallbacks(deadline)
                    finish()
                }
            }
        }, ContextCompat.getMainExecutor(app))
    }

    internal data class Snapshot(
        val id: String? = null, val title: String? = null, val artist: String? = null,
        val playing: Boolean = false, val previous: Boolean = false, val next: Boolean = false,
        val favorite: Boolean = false,
    ) { val song: Boolean get() = id?.matches(Regex("song:[1-9][0-9]{0,12}")) == true }

    companion object {
        private const val PREFIX = "mx.sntss1puebla.credenciales.widget."
        private const val PLAY = PREFIX + "PLAY_PAUSE"
        private const val PREVIOUS = PREFIX + "PREVIOUS"
        private const val NEXT = PREFIX + "NEXT"
        private const val LIKE = PREFIX + "LIKE"
        private const val UNLIKE = PREFIX + "UNLIKE"
        internal const val EXPECTED_SONG = "expected_song"
        internal const val FAVORITE = "favorite"
        internal val setFavoriteCommand = SessionCommand("radio.widget.favorite.set", Bundle.EMPTY)
        private val actions = setOf(PLAY, PREVIOUS, NEXT, LIKE, UNLIKE)

        private var latest = Snapshot()
        private var publishedOnce = false
        private var artwork: Bitmap? = null
        private var artworkId: String? = null
        private var requestedId: String? = null
        private val covers = Executors.newSingleThreadExecutor()

        /** Called only on playback's main looper, even when the activity is closed. */
        internal fun publish(context: Context, player: Player?) {
            val item = player?.currentMediaItem
            val id = item?.mediaId
            val next = Snapshot(id, item?.mediaMetadata?.title?.toString(), item?.mediaMetadata?.artist?.toString(),
                player != null && player.playWhenReady && player.playbackState != Player.STATE_ENDED &&
                    player.playerError == null,
                player?.hasPreviousMediaItem() == true, player?.hasNextMediaItem() == true,
                id?.startsWith("song:") == true && RadioPreferences.isFavorite(context, id))
            if (publishedOnce && latest == next) return
            publishedOnce = true
            if (latest.id != next.id) {
                artwork = null; artworkId = null; requestedId = null
            }
            latest = next
            renderAll(context)
        }

        private fun renderAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, RadioHomeWidget::class.java))
            if (ids.isNotEmpty()) render(context, manager, ids)
        }

        private fun render(context: Context, manager: AppWidgetManager, ids: IntArray) {
            if (ids.isEmpty()) return
            val state = latest
            manager.updateAppWidget(ids, views(context, state, artwork.takeIf { artworkId == state.id }))
            val song = state.id?.removePrefix("song:")?.toIntOrNull()?.takeIf { state.song && it > 0 }
            if (song == null || requestedId == state.id || artworkId == state.id) return
            requestedId = state.id
            val app = context.applicationContext
            covers.execute {
                val bitmap = runCatching {
                    app.contentResolver.openFileDescriptor(RadioArtworkProvider.uri(song), "r")?.use { file ->
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFileDescriptor(file.fileDescriptor, null, bounds)
                        var sample = 1
                        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 384) sample *= 2
                        val decoded = BitmapFactory.decodeFileDescriptor(file.fileDescriptor, null,
                            BitmapFactory.Options().apply { inSampleSize = sample }) ?: return@use null
                        val factor = minOf(1f, 192f / maxOf(decoded.width, decoded.height))
                        if (factor >= 1f) decoded else Bitmap.createScaledBitmap(decoded,
                            (decoded.width * factor).toInt().coerceAtLeast(1),
                            (decoded.height * factor).toInt().coerceAtLeast(1), true)
                    }
                }.getOrNull()
                Handler(Looper.getMainLooper()).post {
                    if (latest.id == state.id) {
                        artwork = bitmap; artworkId = state.id
                        runCatching { renderAll(app) }
                    }
                }
            }
        }

        internal fun views(context: Context, state: Snapshot, bitmap: Bitmap? = null): RemoteViews {
            fun pending(action: String, request: Int, expected: String? = null): PendingIntent {
                val intent = Intent(context, RadioHomeWidget::class.java).setAction(action)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                if (expected != null) {
                    intent.putExtra(EXPECTED_SONG, expected)
                    intent.data = android.net.Uri.parse("radio-widget://favorite/${android.net.Uri.encode(expected)}")
                }
                return PendingIntent.getBroadcast(context, request, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            }
            val open = PendingIntent.getActivity(context, 198, Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            return RemoteViews(context.packageName, R.layout.widget_radio_home).apply {
                setTextViewText(R.id.widget_title, state.title ?: context.getString(R.string.app_name))
                setTextViewText(R.id.widget_artist, state.artist ?: context.getString(R.string.radio_widget_start))
                if (bitmap == null) setImageViewResource(R.id.widget_artwork, R.drawable.ic_radio)
                else setImageViewBitmap(R.id.widget_artwork, bitmap)
                setImageViewResource(R.id.widget_play, if (state.playing) R.drawable.ic_control_pause else R.drawable.ic_control_play)
                setContentDescription(R.id.widget_play, context.getString(if (state.playing) R.string.radio_paused else R.string.play_radio_car))
                setContentDescription(R.id.widget_favorite, context.getString(if (state.favorite) R.string.radio_widget_favorited else R.string.radio_widget_favorite))
                setImageViewResource(R.id.widget_favorite, if (state.favorite)
                    R.drawable.radio_widget_thumb_up_selected else R.drawable.radio_widget_thumb_up)
                for ((id, enabled) in listOf(R.id.widget_previous to state.previous, R.id.widget_next to state.next,
                    R.id.widget_favorite to state.song, R.id.widget_unfavorite to (state.song && state.favorite))) {
                    setFloat(id, "setAlpha", if (enabled) 1f else .38f)
                    setBoolean(id, "setEnabled", enabled)
                }
                setOnClickPendingIntent(R.id.widget_title, open)
                setOnClickPendingIntent(R.id.widget_artist, open)
                setOnClickPendingIntent(R.id.widget_artwork, open)
                setOnClickPendingIntent(R.id.widget_play, pending(PLAY, 190))
                setOnClickPendingIntent(R.id.widget_previous, pending(PREVIOUS, 191))
                setOnClickPendingIntent(R.id.widget_next, pending(NEXT, 192))
                setOnClickPendingIntent(R.id.widget_favorite, pending(LIKE, 193, state.id))
                setOnClickPendingIntent(R.id.widget_unfavorite, pending(UNLIKE, 194, state.id))
            }
        }
    }
}
