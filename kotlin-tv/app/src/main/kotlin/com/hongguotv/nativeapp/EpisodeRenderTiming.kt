// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import androidx.media3.common.C
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer

/** The main thread sets a deadline. The playback thread reports when the audio sink runs dry. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class EpisodeRenderTiming {
    private companion object {
        const val PRESSURE_MS = 3_000L
        const val FRAME_US = 33_000L // Roughly one frame of the 30 fps Full HD stream.
    }

    @Volatile private var protectUntilUs = 0L
    private var audioReady: Boolean? = null
    private var videoReady: Boolean? = null
    private data class EmptySink(val atMs: Long, val renderGapMs: Long, val inputGapMs: Long)
    @Volatile private var lastEmpty: EmptySink? = null

    // Playback thread only. Reuse Media3's loop timestamp and existing sink queries.
    private var cycleUs = C.TIME_UNSET
    private var previousUs = C.TIME_UNSET
    private var acceptedUs = C.TIME_UNSET
    private var hadData = false

    fun readiness(track: Int, ready: Boolean) {
        when (track) {
            C.TRACK_TYPE_AUDIO -> audioReady = ready
            C.TRACK_TYPE_VIDEO -> videoReady = ready
        }
    }

    fun underPressure(nowMs: Long) = nowMs * 1000 < protectUntilUs

    fun diagnostics(nowMs: Long): String {
        val status = "audioReady=$audioReady videoReady=$videoReady shortWake=${underPressure(nowMs)}"
        val sample = lastEmpty?.takeIf { nowMs - it.atMs in 0..PRESSURE_MS } ?: return status
        return "$status sinkEmptyAgoMs=${nowMs - sample.atMs} renderGapMs=${sample.renderGapMs} " +
            "sinkInputGapMs=${sample.inputGapMs}"
    }

    fun droppedFrames(nowMs: Long, count: Int, intervalMs: Long) {
        // Require at least six frames and three drops per second across the reported interval.
        if (count >= 6 && intervalMs in 1..(count * 1000L / 3)) protectAudio(nowMs)
    }

    fun protectAudio(nowMs: Long) {
        protectUntilUs = maxOf(protectUntilUs, (nowMs + PRESSURE_MS) * 1000)
    }

    fun clearPressure() {
        protectUntilUs = 0L
        lastEmpty = null
    }

    fun observeSink(sink: AudioSink): AudioSink = object : ForwardingAudioSink(sink) {
        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            val before = buffer.position()
            val handled = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            // A partial write counts. A retry that accepts no data must not hide a supply gap.
            if (buffer.position() > before) acceptedUs = cycleUs
            return handled
        }

        override fun hasPendingData(): Boolean {
            val pending = super.hasPendingData()
            if (hadData && !pending && previousUs != C.TIME_UNSET && acceptedUs != C.TIME_UNSET &&
                cycleUs >= previousUs && cycleUs >= acceptedUs) {
                lastEmpty = EmptySink(cycleUs / 1000, (cycleUs - previousUs) / 1000, (cycleUs - acceptedUs) / 1000)
            }
            hadData = pending
            return pending
        }

        override fun flush() {
            resetCycles()
            lastEmpty = null
            super.flush()
        }
    }

    private fun resetCycles() {
        cycleUs = C.TIME_UNSET
        previousUs = C.TIME_UNSET
        acceptedUs = C.TIME_UNSET
        hadData = false
    }

    fun configure(renderers: Array<Renderer>) {
        // The playback loop renders in array order. Feed the audio clock before draining
        // a backlog of video frames. Leave extension renderers and their ordering alone.
        if (renderers.size < 2 || renderers[0].trackType != C.TRACK_TYPE_VIDEO ||
            renderers[1].trackType != C.TRACK_TYPE_AUDIO ||
            renderers.count { it.trackType == C.TRACK_TYPE_VIDEO || it.trackType == C.TRACK_TYPE_AUDIO } != 2) return
        val video = renderers[0]
        val audio = renderers[1]
        renderers[0] = object : ForwardingRenderer(audio) {
            override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
                previousUs = cycleUs
                cycleUs = if (state == Renderer.STATE_STARTED) elapsedRealtimeUs else C.TIME_UNSET
                super.render(positionUs, elapsedRealtimeUs)
            }

            override fun stop() {
                resetCycles()
                super.stop()
            }

            override fun getDurationToProgressUs(positionUs: Long, elapsedRealtimeUs: Long): Long {
                val delay = super.getDurationToProgressUs(positionUs, elapsedRealtimeUs)
                // Only shorten long active waits during a burst. Keep earlier deadlines,
                // idle scheduling and Media3's readiness, clock and end-of-stream rules.
                if (elapsedRealtimeUs >= protectUntilUs || delay <= FRAME_US ||
                    delay >= Renderer.DEFAULT_IDLE_DURATION_TO_PROGRESS_US ||
                    state != Renderer.STATE_STARTED || video.state != Renderer.STATE_STARTED ||
                    hasReadStreamToEnd()) return delay
                return FRAME_US
            }
        }
        renderers[1] = video
    }
}
