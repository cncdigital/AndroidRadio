package mx.sntss1puebla.credenciales

import android.content.Context
import androidx.media3.common.Player

internal object RadioPlaybackActions {
    // External controllers should skip songs rather than offer podcast-style 10-second jumps.
    fun externalCommands(): Player.Commands = Player.Commands.Builder()
        .addAllCommands()
        .remove(Player.COMMAND_SEEK_BACK)
        .remove(Player.COMMAND_SEEK_FORWARD)
        // The weighted queue owns shuffle. Native shuffle would also shuffle commercials.
        .remove(Player.COMMAND_SET_SHUFFLE_MODE)
        .build()

    fun canShuffleUpcoming(context: Context, player: Player): Boolean {
        val current = player.currentMediaItemIndex
        if (current !in 0 until player.mediaItemCount) return false
        // Five priority tiers. Seven distinct IDs guarantee a tie even after
        // excluding a duplicate of the current track at the head of the queue.
        val pending = (current + 1 until player.mediaItemCount).asSequence()
            .map(player::getMediaItemAt).filter { it.mediaId.startsWith("song:") }
            .distinctBy { it.mediaId }.take(7).toList()
        if (pending.size < 2) return false
        if (pending.size == 7) return true
        // Dry run without consuming randomness or rewriting the queue.
        return RadioPreferences.order(context, pending, player.currentMediaItem?.mediaId,
            forceMix = true, keepTieOrder = true) != pending
    }

    fun resume(player: Player) {
        if (player.playbackState == Player.STATE_IDLE || player.playerError != null) player.prepare()
        if (player.playbackState == Player.STATE_ENDED) player.seekToDefaultPosition()
        player.play()
    }
}
