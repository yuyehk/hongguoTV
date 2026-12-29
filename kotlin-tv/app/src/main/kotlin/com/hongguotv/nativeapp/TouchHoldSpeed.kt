// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView

/** Touch the video surface only. Child controls and non-touch input keep their own handlers. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class TouchHoldSpeed(
    private val view: PlayerView,
    private val allowed: () -> Boolean,
) : View.OnTouchListener, Player.Listener {
    private val slop = ViewConfiguration.get(view.context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var tracking = false
    private var held = false
    private var owner: Player? = null
    private var original: PlaybackParameters? = null

    private val start = Runnable {
        if (!tracking) return@Runnable
        held = true
        val player = owner ?: return@Runnable
        if (player !== view.player || !allowed() || !player.playWhenReady ||
            player.currentMediaItem == null || player.playbackState == Player.STATE_ENDED ||
            player.playerError != null || player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
        ) return@Runnable
        original = player.playbackParameters
        player.setPlaybackSpeed(2f)
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    init { view.setOnTouchListener(this) }

    override fun onTouch(v: View, event: MotionEvent): Boolean {
        // A system-generated cancellation may have SOURCE_UNKNOWN.
        val interrupted = tracking && event.actionMasked == MotionEvent.ACTION_CANCEL
        if (!interrupted && !event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancel()
                tracking = true
                downX = event.x
                downY = event.y
                owner = view.player
                owner?.addListener(this)
                view.postDelayed(start, ViewConfiguration.getLongPressTimeout().toLong())
            }
            MotionEvent.ACTION_MOVE -> if (tracking && moved(event)) cancel()
            MotionEvent.ACTION_UP -> {
                val tap = tracking && !held && !moved(event)
                cancel()
                if (tap) v.performClick()
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> cancel()
        }
        return true
    }

    private fun moved(event: MotionEvent): Boolean {
        val dx = event.x - downX
        val dy = event.y - downY
        return dx * dx + dy * dy > slop * slop
    }

    fun cancel() {
        if (!tracking) return
        view.removeCallbacks(start)
        tracking = false
        held = false
        val player = owner
        val restore = original
        owner = null
        original = null
        player?.removeListener(this)
        if (restore != null && player != null && player === view.player && player.playbackParameters.speed == 2f) {
            player.playbackParameters = restore
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = cancel()
    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (!playWhenReady) cancel()
    }
    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) cancel()
    }
    override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
        if (playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) cancel()
    }
}
