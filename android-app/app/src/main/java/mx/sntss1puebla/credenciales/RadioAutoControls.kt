package mx.sntss1puebla.credenciales

import android.os.Bundle
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand

@androidx.annotation.OptIn(UnstableApi::class)
internal object RadioAutoControls {
    val karaoke = SessionCommand("radio.karaoke.toggle", Bundle.EMPTY)
    val favorite = SessionCommand("radio.favorite.toggle", Bundle.EMPTY)
    val shuffle = SessionCommand("radio.queue.shuffle", Bundle.EMPTY)

    fun commands(includeKaraoke: Boolean) =
        MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
            .add(shuffle).add(favorite)
            .apply { if (includeKaraoke) add(karaoke) }
            .build()

    // Leave CENTRAL/BACK/FORWARD to the native play/pause and skip actions. Media3
    // converts explicit BACK/FORWARD preferences into custom actions on legacy hosts.
    fun buttons(songId: String?, saved: Boolean, canShuffle: Boolean, singing: Boolean): List<CommandButton> {
        val mix = CommandButton.Builder(CommandButton.ICON_SHUFFLE_ON)
            .setDisplayName("Aleatorio")
            .setSessionCommand(shuffle)
            .setSlots(CommandButton.SLOT_BACK_SECONDARY, CommandButton.SLOT_FORWARD_SECONDARY, CommandButton.SLOT_OVERFLOW)
            .setEnabled(canShuffle)
            .build()
        val heart = RadioFavoriteAction.button(favorite, songId, saved)
        val voice = CommandButton.Builder(CommandButton.ICON_SETTINGS)
            .setDisplayName(if (singing) "Apagar karaoke" else "Karaoke · reducir voz")
            .setSessionCommand(karaoke)
            .setSlots(CommandButton.SLOT_OVERFLOW)
            .build()
        // Media3 can allocate a slot even to a disabled button. Give the only
        // secondary slot to the usable action on short queues.
        return if (!canShuffle && heart.isEnabled) listOf(heart, mix, voice)
        else listOf(mix, heart, voice)
    }
}
