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
import androidx.media3.session.MediaController
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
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

    @Test fun oneSecondarySlotGoesToAnEnabledAction() = withPlayer { player ->
        for (slot in listOf(CommandButton.SLOT_BACK_SECONDARY, CommandButton.SLOT_FORWARD_SECONDARY)) {
            val screen = CommandButton.DisplayConstraints.Builder().setMaxButtonsForSlot(slot, 1).build()
            for (canShuffle in listOf(true, false)) {
                val buttons = RadioAutoControls.buttons("song:2", false, canShuffle, false)
                val visible = screen.resolve(buttons, player).single { it.slots.get(0) == slot }
                assertTrue(visible.isEnabled)
                assertEquals(if (canShuffle) RadioAutoControls.shuffle else RadioAutoControls.favorite,
                    visible.sessionCommand)
            }
        }
    }

    @Test fun shuffleNeedsTwoDistinctUpcomingSongsAndIgnoresCommercials() = withPlayer { player ->
        fun pending(vararg ids: String) {
            player.setMediaItems((listOf("song:1") + ids).map {
                MediaItem.Builder().setMediaId(it).setUri("file:///test.mp3").build()
            }, 0, 12_000)
        }
        pending("commercial:1", "song:2", "song:2")
        assertFalse(RadioPlaybackActions.canShuffleUpcoming(context, player))
        pending("song:2", "commercial:1", "song:3")
        assertTrue(RadioPlaybackActions.canShuffleUpcoming(context, player))
        player.seekToNext()
        assertFalse(RadioPlaybackActions.canShuffleUpcoming(context, player))
        player.clearMediaItems()
        assertFalse(RadioPlaybackActions.canShuffleUpcoming(context, player))
    }

    @Test fun carSelectionKeepsBrowseNeighborsWithoutReRanking() = withPlayer { player ->
        val catalog = (0 until player.mediaItemCount).map(player::getMediaItemAt)
        for (index in catalog.indices) {
            val cycle = RadioQueueResolver.resolve(listOf(catalog[index]), -1, catalog).startCycleHere()
            assertEquals(0, cycle.startIndex)
            assertEquals(catalog.size, cycle.mediaItems.distinctBy { it.mediaId }.size)
            player.setMediaItems(cycle.mediaItems, cycle.startIndex, 45_000L)
            assertEquals(catalog[index].mediaId, player.currentMediaItem?.mediaId)
            player.seekToPrevious()
            assertEquals(catalog[(index + 2) % 3].mediaId, player.currentMediaItem?.mediaId)
            player.seekToNext()
            player.seekToNext()
            assertEquals(catalog[(index + 1) % 3].mediaId, player.currentMediaItem?.mediaId)
        }
    }

    @Test fun connectionPolicySeparatesCarNotificationPhoneAndUntrustedClients() = withPlayer { player ->
        val callback = RadioPlaybackService().callback
        val session = MediaLibraryService.MediaLibrarySession.Builder(context, player, callback)
            .setId("auto-policy").build()
        try {
            fun connect(pkg: String, trusted: Boolean = true, notification: Boolean = false):
                MediaSession.ConnectionResult {
                val hints = Bundle().apply {
                    if (notification) putBoolean(MediaController.KEY_MEDIA_NOTIFICATION_CONTROLLER_FLAG, true)
                }
                val uid = if (pkg == context.packageName) android.os.Process.myUid() else 54321
                val info = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                    pkg, 10, uid, 1, 1, trusted, hints, true)
                return callback.onConnectAsync(session, info).get(1, TimeUnit.SECONDS)
            }
            val car = "com.google.android.projection.gearhead"
            for (result in listOf(connect(car), connect("com.android.car.media"),
                    connect(context.packageName, notification = true))) {
                assertEquals(RadioPlaybackActions.externalCommands(), result.availablePlayerCommands)
                assertTrue(result.availableSessionCommands.contains(RadioAutoControls.favorite))
                assertTrue(result.availableSessionCommands.contains(RadioAutoControls.shuffle))
                assertTrue(result.availableSessionCommands.contains(RadioAutoControls.karaoke))
            }
            val phone = connect(context.packageName)
            assertTrue(phone.availablePlayerCommands.contains(Player.COMMAND_SEEK_BACK))
            assertFalse(phone.availableSessionCommands.contains(RadioAutoControls.karaoke))
            val unknown = connect(car, trusted = false)
            assertFalse(unknown.availableSessionCommands.contains(RadioAutoControls.favorite))
            assertFalse(unknown.availableSessionCommands.contains(RadioAutoControls.shuffle))
            assertFalse(unknown.availablePlayerCommands.contains(Player.COMMAND_PLAY_PAUSE))
            assertEquals(1, player.currentMediaItemIndex)
            assertEquals(45_000L, player.currentPosition)
            assertFalse(player.playWhenReady)
        } finally {
            session.release()
        }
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
