// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

/** Main-thread samples. Count only current-item media, never the queued successor. */
internal class PlaybackHealth {
    enum class Action { NONE, OVERLOADED, FROZEN }

    private data class Sample(val time: Long, val position: Long, val frames: Int, val drops: Int,
        val underruns: Int, val speed: Float)
    private var start: Sample? = null
    private var previous: Sample? = null
    private var stillSince = 0L
    private var pictureStall: Sample? = null
    private var underruns = 0

    fun audioUnderrun() { underruns++ }
    fun reset() {
        start = null
        previous = null
        pictureStall = null
        underruns = 0
    }

    fun observe(now: Long, position: Long, ahead: Long, speed: Float, frames: Int, drops: Int): Action {
        if (!speed.isFinite() || speed <= 0 || ahead < 5_000 * speed) {
            reset()
            return Action.NONE
        }
        val sample = Sample(now, position, frames, drops, underruns, speed)
        val last = previous
        previous = sample
        if (last == null || now - last.time !in 1..3_000 || speed != last.speed ||
            frames < last.frames || drops < last.drops || position < last.position ||
            position - last.position > (now - last.time) * speed + 1_000) {
            start = sample
            pictureStall = null
            stillSince = now
            return Action.NONE
        }
        if (position != last.position || frames != last.frames) stillSince = now
        // A moving audio clock alone is not proof of a moving image. Require continued
        // decoder drops as well, so intentional still frames do not restart the episode.
        val stalled = if (position > last.position && frames == last.frames && drops > last.drops)
            pictureStall ?: last else null
        pictureStall = stalled
        if (now - stillSince >= 6_000 ||
            stalled != null && now - stalled.time >= 6_000 && drops - stalled.drops >= 12) {
            reset()
            return Action.FROZEN
        }
        val first = start ?: return Action.NONE
        val elapsed = now - first.time
        if (elapsed < 8_000) return Action.NONE
        start = sample
        // Require independent audio, video and clock evidence, not isolated dropped frames.
        return if (underruns - first.underruns >= 3 && drops - first.drops >= 6 &&
            position - first.position < elapsed * speed * 0.85f) Action.OVERLOADED else Action.NONE
    }

}
