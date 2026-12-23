package mx.sntss1puebla.credenciales

import android.os.Bundle
import androidx.media3.session.CommandButton
import androidx.media3.session.SessionCommand
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RadioFavoriteActionTest {
    private val toggle = SessionCommand("radio.favorite.toggle", Bundle.EMPTY)

    @Test fun heartOffersSecondarySpaceAndLegacyFallbackWithoutReplacingNavigation() {
        val button = RadioFavoriteAction.button(toggle, "song:synthetic", false)
        assertEquals(CommandButton.SLOT_BACK_SECONDARY, button.slots.get(0))
        assertEquals(CommandButton.SLOT_FORWARD_SECONDARY, button.slots.get(1))
        assertEquals(CommandButton.SLOT_OVERFLOW, button.slots.get(2))
        assertEquals(3, button.slots.length())
        assertEquals(toggle, button.sessionCommand)
    }

    @Test fun heartMatchesCurrentSongAndIsInactiveOnOtherItems() {
        val empty = RadioFavoriteAction.button(toggle, "song:synthetic", false)
        val filled = RadioFavoriteAction.button(toggle, "song:synthetic", true)
        assertTrue(empty.isEnabled)
        assertTrue(filled.isEnabled)
        assertEquals(CommandButton.ICON_HEART_UNFILLED, empty.icon)
        assertEquals(CommandButton.ICON_HEART_FILLED, filled.icon)
        assertFalse(RadioFavoriteAction.button(toggle, "ad:synthetic", false).isEnabled)
        assertFalse(RadioFavoriteAction.button(toggle, null, false).isEnabled)
    }
}
