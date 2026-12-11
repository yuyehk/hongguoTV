// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

/** Per-episode observation; inactive time must never count as a playback stall. */
internal class PlaybackStallGuard(private val timeoutMs: Long = 20_000) {
    enum class Action { NONE, FRAME_CONFIRMED, RETRY_FIRST_FRAME, FIRST_FRAME_FAILED, BUFFER_STALLED }
    private data class FrameProgress(val decoder: Any?, val frames: Int, val position: Long, val at: Long)
    private data class BufferProgress(val position: Long, val buffered: Long, val since: Long)
    private var firstFrameSince: Long? = null
    private var firstFrameBuffered = 0L
    private var frameProgress: FrameProgress? = null
    private var bufferProgress: BufferProgress? = null
    private var firstFrameRetries = 0
    var waitingForFirstFrame = true
        private set

    fun beginEpisode(resetRetry: Boolean = true) {
        waitingForFirstFrame = true
        if (resetRetry) firstFrameRetries = 0
        suspendObservation()
    }
    fun rendered() {
        waitingForFirstFrame = false
        firstFrameRetries = 0
        suspendObservation()
    }
    fun suspendObservation() {
        firstFrameSince = null
        frameProgress = null
        bufferProgress = null
    }

    fun observe(now: Long, positionMs: Long, bufferedMs: Long, buffering: Boolean,
        eligible: Boolean, decoder: Any? = null, frames: Int = 0): Action {
        if (!eligible) {
            suspendObservation()
            return Action.NONE
        }
        if (waitingForFirstFrame) {
            // Media3 may omit the new first-frame callback when reusing a renderer. A moving
            // audio clock alone is insufficient: output frames from the same decoder must advance.
            val previous = frameProgress
            if (previous != null && now - previous.at in 0..3_000 && decoder != null &&
                decoder === previous.decoder && frames > previous.frames && positionMs > previous.position) {
                rendered()
                return Action.FRAME_CONFIRMED
            }
            if (previous == null || now - previous.at !in 0..3_000 ||
                positionMs < previous.position || decoder !== previous.decoder)
                frameProgress = FrameProgress(decoder, frames, positionMs, now)
            val since = firstFrameSince
            if (since == null || now < since || buffering && bufferedMs > firstFrameBuffered) {
                firstFrameSince = now
                firstFrameBuffered = bufferedMs
                return Action.NONE
            }
            if (now - since < timeoutMs) return Action.NONE
            suspendObservation()
            return if (firstFrameRetries++ == 0) Action.RETRY_FIRST_FRAME else Action.FIRST_FRAME_FAILED
        }
        if (!buffering) {
            bufferProgress = null
            return Action.NONE
        }
        val previous = bufferProgress
        if (previous == null || now < previous.since || positionMs != previous.position || bufferedMs > previous.buffered) {
            bufferProgress = BufferProgress(positionMs, bufferedMs, now)
            return Action.NONE
        }
        if (now - previous.since < timeoutMs) return Action.NONE
        bufferProgress = null
        return Action.BUFFER_STALLED
    }
}
