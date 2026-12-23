package mx.sntss1puebla.credenciales

import androidx.media3.session.CommandButton
import androidx.media3.session.SessionCommand

internal object RadioFavoriteAction {
    fun button(command: SessionCommand, mediaId: String?, favorite: Boolean): CommandButton =
        CommandButton.Builder(if (favorite) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED)
            .setDisplayName(if (favorite) "Quitar de favoritos" else "Guardar favorito")
            .setSessionCommand(command)
            // Offer a visible secondary position; keep a fallback for legacy hosts.
            .setSlots(CommandButton.SLOT_BACK_SECONDARY, CommandButton.SLOT_FORWARD_SECONDARY, CommandButton.SLOT_OVERFLOW)
            .setEnabled(mediaId?.startsWith("song:") == true)
            .build()
}
