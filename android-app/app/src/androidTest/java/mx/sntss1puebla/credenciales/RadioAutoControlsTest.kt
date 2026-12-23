package mx.sntss1puebla.credenciales

import android.content.ComponentName
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionError
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class RadioAutoControlsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    private fun <T> onMain(block: () -> T): T {
        val task = FutureTask<T> { block() }
        instrumentation.runOnMainSync(task)
        return task.get()
    }

    private fun withPlayer(block: (ExoPlayer) -> Unit) {
        onMain {
            val player = RadioMusicPlayerFactory.create(
                context, DefaultMediaSourceFactory(context), KaraokeAudioProcessor(), false)
            try {
                // No prepare/play: use a masked timeline, without network or audio output.
                player.setMediaItems((1..3).map {
                    MediaItem.Builder().setMediaId("song:$it").setUri("file:///test-$it.mp3").build()
                }, 1, 45_000L)
                block(player)
            } finally {
                player.release()
            }
        }
    }

    @Test fun nativePreviousLateInSongAndRepeatAll() = withPlayer { player ->
        assertEquals(45_000L, player.currentPosition)
        player.seekToPrevious()
        assertEquals(0, player.currentMediaItemIndex)
        player.seekToPreviousMediaItem()
        assertEquals(2, player.currentMediaItemIndex)
        player.seekToNext()
        assertEquals(0, player.currentMediaItemIndex)
        player.seekToNextMediaItem()
        assertEquals(1, player.currentMediaItemIndex)
        assertFalse(player.playWhenReady)
    }

    @Test fun fiveSlotsKeepNativeSkipsAndCompactHostsKeepFallbacks() = withPlayer { player ->
        val buttons = RadioAutoControls.buttons("song:1", false, true, false)
        val five = CommandButton.DisplayConstraints.Builder()
            .setMaxButtonsForSlot(CommandButton.SLOT_BACK_SECONDARY, 1)
            .setMaxButtonsForSlot(CommandButton.SLOT_FORWARD_SECONDARY, 1)
            .build().resolve(buttons, player).associateBy { it.slots.get(0) }
        assertEquals(Player.COMMAND_PLAY_PAUSE, five.getValue(CommandButton.SLOT_CENTRAL).playerCommand)
        assertEquals(Player.COMMAND_SEEK_TO_PREVIOUS, five.getValue(CommandButton.SLOT_BACK).playerCommand)
        assertEquals(Player.COMMAND_SEEK_TO_NEXT, five.getValue(CommandButton.SLOT_FORWARD).playerCommand)
        assertEquals(RadioAutoControls.shuffle, five.getValue(CommandButton.SLOT_BACK_SECONDARY).sessionCommand)
        assertEquals(RadioAutoControls.favorite, five.getValue(CommandButton.SLOT_FORWARD_SECONDARY).sessionCommand)
        assertEquals(RadioAutoControls.karaoke, five.getValue(CommandButton.SLOT_OVERFLOW).sessionCommand)
        val compact = CommandButton.DisplayConstraints.Builder().build().resolve(buttons, player)
        assertEquals(buttons.map { it.sessionCommand },
            compact.filter { it.slots.get(0) == CommandButton.SLOT_OVERFLOW }.map { it.sessionCommand })
    }

    @Test fun commandsMatchButtonsAndDisabledStates() {
        val car = RadioAutoControls.commands(true)
        val phone = RadioAutoControls.commands(false)
        val buttons = RadioAutoControls.buttons("song:1", true, true, false)
        for (button in buttons) assertTrue(car.contains(requireNotNull(button.sessionCommand)))
        assertTrue(phone.contains(RadioAutoControls.shuffle))
        assertTrue(phone.contains(RadioAutoControls.favorite))
        assertFalse(phone.contains(RadioAutoControls.karaoke))
        assertEquals(CommandButton.ICON_HEART_FILLED, buttons[1].icon)
        val empty = RadioAutoControls.buttons(null, false, false, false)
        assertFalse(empty[0].isEnabled)
        assertFalse(empty[1].isEnabled)
        val commercial = RadioAutoControls.buttons("commercial:1", false, true, true)
        assertTrue(commercial[0].isEnabled)
        assertFalse(commercial[1].isEnabled)
        assertEquals("Apagar karaoke", commercial[2].displayName.toString())
    }

    // Run in a clean test profile. Connect through the manifest, without launching MainActivity.
    @Test fun coldBrowserConnectsTwiceWithoutAutoplayOrEmptyQueueSuccess() {
        repeat(2) {
            val connection = onMain {
                MediaBrowser.Builder(context,
                    SessionToken(context, ComponentName(context, RadioPlaybackService::class.java)))
                    .buildAsync()
            }
            val browser = connection.get(10, TimeUnit.SECONDS)
            try {
                val root = onMain { browser.getLibraryRoot(null) }.get(5, TimeUnit.SECONDS)
                assertEquals(RadioCatalog.ROOT_ID, root.value?.mediaId)
                onMain {
                    assertFalse(browser.playWhenReady)
                    assertEquals(0, browser.mediaItemCount)
                }
                for (command in listOf(RadioAutoControls.favorite, RadioAutoControls.shuffle)) {
                    val result = onMain { browser.sendCustomCommand(command, Bundle.EMPTY) }
                        .get(5, TimeUnit.SECONDS)
                    assertEquals(SessionError.ERROR_INVALID_STATE, result.resultCode)
                }
            } finally {
                onMain { browser.release() }
            }
        }
    }
}
