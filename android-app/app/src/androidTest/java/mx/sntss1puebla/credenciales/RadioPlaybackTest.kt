package mx.sntss1puebla.credenciales

import android.os.Handler
import android.os.Looper
import android.os.Bundle
import android.view.LayoutInflater
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Runs the production audio output on Android, beyond a compiler/PCM-only check. */
@RunWith(AndroidJUnit4::class)
class RadioPlaybackTest {
    private fun <T> onMain(action: () -> T): T {
        val task = FutureTask<T> { action() }
        Handler(Looper.getMainLooper()).post(task)
        return task.get(10, TimeUnit.SECONDS)
    }
    private fun tone(segmented: Boolean = false): File {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val rate = 44100
        val frames = rate * if (segmented) 6 else 4
        val dataBytes = frames * 4
        val out = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray()).putInt(36 + dataBytes).put("WAVEfmt ".toByteArray())
        out.putInt(16).putShort(1.toShort()).putShort(2.toShort()).putInt(rate).putInt(rate * 4).putShort(4.toShort()).putShort(16.toShort())
        out.put("data".toByteArray()).putInt(dataBytes)
        repeat(frames) { i ->
            val frequency = if (segmented && i >= rate * 4) 8000 else 440
            val amplitude = if (segmented && i >= rate * 2 && i < rate * 4) 0 else 5000
            val sample = (kotlin.math.sin(i * 2 * Math.PI * frequency / rate) * amplitude).toInt().toShort()
            out.putShort(sample).putShort(sample)
        }
        return File(context.cacheDir, "radio-playback-test.wav").apply { writeBytes(out.array()) }
    }
    private fun awaitMusic(player: ExoPlayer) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            val info = onMain { Triple(player.playerError, player.isPlaying, player.currentPosition) }
            assertNull("Audio output failed: ${info.first?.errorCodeName}", info.first)
            if (info.second && info.third >= 200) return
            Thread.sleep(50)
        }
        fail("Reproducir remained stalled at ${onMain { player.currentPosition }} ms")
    }

    @Test fun shuffleButtonIsVisibleOnPhoneAndFullscreenPlayer() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val phoneLayout = LayoutInflater.from(context).inflate(R.layout.activity_main, null, false)
        val fullscreenLayout = LayoutInflater.from(context).inflate(R.layout.dialog_radio_fullscreen, null, false)
        assertNotNull(phoneLayout.findViewById<android.widget.ImageButton>(R.id.radio_shuffle))
        assertNotNull(fullscreenLayout.findViewById<android.widget.ImageButton>(R.id.full_shuffle))
    }

    @Test fun youtubePilotIsHiddenByDefaultAndLyricsRemainUnchangedInBothLayouts() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val phone = LayoutInflater.from(context).inflate(R.layout.activity_main, null, false)
        val full = LayoutInflater.from(context).inflate(R.layout.dialog_radio_fullscreen, null, false)
        assertEquals(android.view.View.GONE, phone.findViewById<android.widget.ImageButton>(R.id.radio_youtube).visibility)
        assertEquals(android.view.View.GONE, full.findViewById<android.widget.ImageButton>(R.id.full_youtube).visibility)
        assertNotNull(phone.findViewById<android.widget.TextView>(R.id.song_lyrics))
        assertNotNull(full.findViewById<android.widget.TextView>(R.id.full_lyric))
    }

    @Test fun queueAdvancesAndWrapsWithoutEndingPlayback() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val wav = tone()
        val transitions = java.util.concurrent.CopyOnWriteArrayList<String>()
        val player = onMain {
            RadioMusicPlayerFactory.create(context, DefaultMediaSourceFactory(context), KaraokeAudioProcessor(), false).apply {
                setAudioAttributes(audioAttributes, false)
                volume = 0f
                addListener(object : Player.Listener {
                    override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) transitions.add(item?.mediaId.orEmpty())
                    }
                })
                setMediaItems(listOf("song:1", "song:2").map {
                    MediaItem.Builder().setMediaId(it).setUri(Uri.fromFile(wav)).build()
                })
                prepare()
                play()
            }
        }
        try {
            awaitMusic(player)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (transitions.size < 2 && System.nanoTime() < deadline) {
                assertNull(onMain { player.playerError })
                Thread.sleep(50)
            }
            assertEquals(listOf("song:2", "song:1"), transitions.take(2))
            assertTrue(onMain { player.playWhenReady })
            assertNotEquals(Player.STATE_ENDED, onMain { player.playbackState })
        } finally {
            onMain { player.release() }
            wav.delete()
        }
    }

    @Test fun ordinaryControllerKeepsDefaultTransportAndCanResumePlayback() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val wav = tone()
        val player = onMain {
            RadioMusicPlayerFactory.create(context, DefaultMediaSourceFactory(context), KaraokeAudioProcessor(), false).apply {
                setAudioAttributes(audioAttributes, false)
                volume = 0f
                setMediaItem(MediaItem.fromUri(Uri.fromFile(wav)))
                prepare()
                play()
            }
        }
        awaitMusic(player)
        val session = onMain {
            MediaLibraryService.MediaLibrarySession.Builder(context, player, RadioPlaybackService().callback)
                .setId("ordinary-controller-test").build()
        }
        val future = onMain { MediaController.Builder(context, session.token).buildAsync() }
        var controller: MediaController? = null
        try {
            controller = future.get(10, TimeUnit.SECONDS)
            onMain {
                // The Auto-specific command filter must not affect the phone/app controller.
                assertTrue("Default seek-back is missing", controller!!.availableCommands.contains(Player.COMMAND_SEEK_BACK))
                assertTrue("Default seek-forward is missing", controller!!.availableCommands.contains(Player.COMMAND_SEEK_FORWARD))
                assertTrue("Play/pause is missing", controller!!.availableCommands.contains(Player.COMMAND_PLAY_PAUSE))
                assertTrue(
                    "Phone controller cannot shuffle upcoming songs",
                    controller!!.isSessionCommandAvailable(SessionCommand("radio.queue.shuffle", Bundle.EMPTY))
                )
                controller!!.play()
            }
            awaitMusic(player)
            onMain { controller!!.pause() }
            val pauseDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (onMain { player.playWhenReady } && System.nanoTime() < pauseDeadline) Thread.sleep(25)
            assertFalse("Controller pause did not reach the player", onMain { player.playWhenReady })
            onMain { controller!!.play() }
            awaitMusic(player)
        } finally {
            onMain { controller?.release(); session.release(); player.release() }
            wav.delete()
        }
    }

    @Test fun pcmFeaturesFollowSeekToSilenceAndNewTrackInsteadOfOldDecodedBuffers() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val wav = tone(segmented = true)
        val consumer = Any()
        RadioAudioAnalysis.setConsumerActive(consumer, true)
        val player = onMain {
            RadioMusicPlayerFactory.create(context, DefaultMediaSourceFactory(context), KaraokeAudioProcessor(), false).apply {
                setAudioAttributes(audioAttributes, false)
                volume = 0f
                setMediaItem(MediaItem.Builder().setMediaId("song:segments").setUri(Uri.fromFile(wav)).build())
                prepare(); play()
            }
        }
        fun awaitFeature(label: String, expected: (RadioAudioFrame) -> Boolean) {
            val frame = RadioAudioFrame()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
            while (System.nanoTime() < deadline) {
                assertNull(onMain { player.playerError })
                if (RadioAudioAnalysis.read(frame) && expected(frame)) return
                Thread.sleep(20)
            }
            fail("PCM features did not follow $label at ${onMain { player.currentPosition }} ms")
        }
        try {
            awaitMusic(player)
            awaitFeature("first tone") { it.rms > 0.09f && it.mid > it.treble }
            onMain { player.seekTo(2500L) }
            awaitFeature("seek to silence") { it.rms == 0f && it.peak == 0f && it.bands.all { band -> band == 0f } }
            onMain { player.seekTo(4500L) }
            awaitFeature("seek to 8 kHz") { it.rms > 0.09f && it.treble > it.mid }
            onMain {
                player.setMediaItem(MediaItem.Builder().setMediaId("song:new-track").setUri(Uri.fromFile(wav)).build())
                player.prepare(); player.play()
            }
            awaitFeature("new track at 440 Hz") { it.rms > 0.09f && it.mid > it.treble }
        } finally {
            onMain { player.release() }
            RadioAudioAnalysis.setConsumerActive(consumer, false)
            wav.delete()
        }
    }

    @Test fun productionMusicSinkPublishesRealPcmFeaturesAndClearsOnPause() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val wav = tone()
        val consumer = Any()
        RadioAudioAnalysis.setConsumerActive(consumer, true)
        try {
            for (karaoke in listOf(false, true)) {
                val player = onMain {
                    RadioMusicPlayerFactory.create(context, DefaultMediaSourceFactory(context),
                        KaraokeAudioProcessor().apply { enabled = karaoke }, karaoke).apply {
                        setAudioAttributes(audioAttributes, false)
                        volume = 0f // Analysis is internal decoded PCM, independent of speaker volume.
                        setMediaItem(MediaItem.Builder().setMediaId("song:pcm-test").setUri(Uri.fromFile(wav)).build())
                        prepare(); play()
                    }
                }
                try {
                    awaitMusic(player)
                    val frame = RadioAudioFrame()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
                    var found = false
                    while (System.nanoTime() < deadline) {
                        if (RadioAudioAnalysis.read(frame) && frame.rms > 0.005f) { found = true; break }
                        Thread.sleep(25)
                    }
                    assertTrue("Production AudioSink did not feed audible PCM to the visualizer", found)
                    assertEquals(if (karaoke) 0.0216f else 0.1079f, frame.rms, 0.008f)
                    assertTrue("440 Hz should excite middle bands", frame.mid > frame.treble)
                    onMain { player.pause() }
                    assertFalse("Paused playback must not expose a moving spectrum", RadioAudioAnalysis.read(frame))
                    onMain { player.play() }
                    awaitMusic(player)
                    onMain {
                        player.setMediaItem(MediaItem.Builder().setMediaId("commercial:pcm-test").setUri(Uri.fromFile(wav)).build())
                        player.prepare(); player.play()
                    }
                    awaitMusic(player)
                    assertFalse("Commercial-only audio must not pretend to be the song spectrum", RadioAudioAnalysis.read(frame))
                } finally { onMain { player.release() } }
                assertFalse("Released output must not leave a stale signal", RadioAudioAnalysis.read(RadioAudioFrame()))
            }
        } finally {
            RadioAudioAnalysis.setConsumerActive(consumer, false)
            wav.delete()
        }
    }

    @Test fun refreshDuringCommercialOrVoiceKeepsPlaybackAndPosition() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val wav = tone(segmented = true)
        fun item(id: String) = MediaItem.Builder().setMediaId(id).setUri(Uri.fromFile(wav)).build()
        val catalog = listOf("song:1", "song:2", "song:3", "song:4").map { item(it) }
        fun mutedPlayer() = ExoPlayer.Builder(context).build().apply {
            setAudioAttributes(audioAttributes, false)
            volume = 0f
        }
        try {
            for (ad in listOf(true, false)) {
                val current = if (ad) item("commercial:7") else catalog[1]
                val player = onMain { mutedPlayer() }
                var voice: ExoPlayer? = null
                try {
                    onMain {
                        val queue = if (ad) listOf(catalog[0], current, catalog[1], catalog[2])
                            else catalog.take(3)
                        player.setMediaItems(queue, 1, 500L)
                        player.prepare()
                        player.play()
                        if (!ad) {
                            voice = mutedPlayer()
                            voice?.setMediaItem(item("voice:test"))
                            voice?.prepare()
                            voice?.play()
                        }
                    }
                    awaitMusic(player)
                    voice?.let { awaitMusic(it) }
                    val before = onMain {
                        val position = player.currentPosition
                        val voicePosition = voice?.currentPosition
                        assertTrue(refreshRadioQueue(player, catalog) { it.reversed() })
                        assertFalse(refreshRadioQueue(player, catalog) { error("Repeated refresh shuffled") })
                        val expected = if (ad) listOf("song:1", "commercial:7", "song:2", "song:4", "song:3")
                            else listOf("song:1", "song:2", "song:4", "song:3")
                        assertEquals(expected, (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId })
                        assertEquals(1, player.currentMediaItemIndex)
                        assertTrue(player.currentPosition >= position)
                        assertTrue(player.playWhenReady)
                        position to voicePosition
                    }
                    Thread.sleep(350)
                    onMain {
                        assertEquals(current.mediaId, player.currentMediaItem?.mediaId)
                        assertTrue(player.currentPosition > before.first)
                        voice?.let {
                            assertEquals("voice:test", it.currentMediaItem?.mediaId)
                            assertTrue(it.currentPosition > requireNotNull(before.second))
                        }
                    }
                } finally {
                    onMain { voice?.release(); player.release() }
                }
            }
        } finally { wav.delete() }
    }

    @Test fun normalAndKaraokeOutputActuallyAdvanceAndResumeAfterStop() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val wav = tone()
        for (karaoke in listOf(false, true, false)) {
            val player = onMain {
                RadioMusicPlayerFactory.create(context, DefaultMediaSourceFactory(context), KaraokeAudioProcessor().apply { enabled = karaoke }, karaoke).apply {
                    // The instrumentation process is not a foreground music UI on Android 15+.
                    // Test the actual output pipeline without requesting background audio focus.
                    setAudioAttributes(audioAttributes, false)
                    volume = 0f
                    setMediaItem(MediaItem.fromUri(Uri.fromFile(wav)))
                    RadioPlaybackActions.resume(this)
                }
            }
            try {
                awaitMusic(player)
                onMain {
                    player.pause()
                    assertFalse(player.playWhenReady)
                    RadioPlaybackActions.resume(player)
                }
                awaitMusic(player)
                onMain {
                    player.stop()
                    player.seekTo(0)
                    assertEquals(Player.STATE_IDLE, player.playbackState)
                    RadioPlaybackActions.resume(player)
                }
                awaitMusic(player)
            } finally { onMain { player.release() } }
        }
        wav.delete()
    }
}
