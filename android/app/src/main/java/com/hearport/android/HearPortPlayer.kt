package com.hearport.android

import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

@UnstableApi
internal class HearPortPlayer(private val stopPlayback: () -> Unit) : SimpleBasePlayer(Looper.getMainLooper()) {
    private var playerState = State.Builder().build()

    fun update(phase: PlaybackPhase, title: String, computer: String?) {
        val playbackState = when (phase) {
            PlaybackPhase.Playing, PlaybackPhase.Interrupted -> Player.STATE_READY
            PlaybackPhase.Connecting, PlaybackPhase.Reconnecting -> Player.STATE_BUFFERING
            else -> Player.STATE_IDLE
        }
        val builder = State.Builder().setAvailableCommands(
            Player.Commands.Builder().addAll(Player.COMMAND_PLAY_PAUSE, Player.COMMAND_STOP,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_METADATA, Player.COMMAND_GET_TIMELINE).build()
        )
        if (playbackState != Player.STATE_IDLE) {
            val info = MediaMetadata.Builder().setTitle(title).setArtist(computer).build()
            val item = MediaItem.Builder().setMediaId("hearport-live").setMediaMetadata(info).build()
            builder.setPlaylist(listOf(MediaItemData.Builder("hearport-live").setMediaItem(item)
                .setIsDynamic(true).build()))
                .setPlaybackState(playbackState)
                .setPlayWhenReady(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            if (phase == PlaybackPhase.Interrupted) {
                builder.setPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS)
            }
        }
        playerState = builder.build()
        invalidateState()
    }

    override fun getState(): State = playerState

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (!playWhenReady) stopPlayback()
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        stopPlayback()
        return Futures.immediateVoidFuture()
    }
}
