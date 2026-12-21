// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import androidx.media3.common.C
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.NoSampleRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.nio.ByteBuffer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class EpisodeRenderTimingTest {
    private class Track(val type: Int) : ForwardingRenderer(object : NoSampleRenderer() {
        override fun getName() = "test"
        override fun render(positionUs: Long, elapsedRealtimeUs: Long) = Unit
    }) {
        var delay = 450_000L
        var active = true
        var ended = false
        var ready = true
        override fun getTrackType() = type
        override fun getState() = if (active) Renderer.STATE_STARTED else Renderer.STATE_ENABLED
        override fun isReady() = ready
        override fun stop() { active = false }
        override fun hasReadStreamToEnd() = ended
        override fun getDurationToProgressUs(positionUs: Long, elapsedRealtimeUs: Long) = delay
    }

    private class Sink : ForwardingAudioSink(DefaultAudioSink.Builder(RuntimeEnvironment.getApplication()).build()) {
        var pending = true
        var acceptBytes = 0
        override fun hasPendingData() = pending
        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            buffer.position(buffer.position() + acceptBytes)
            return !buffer.hasRemaining()
        }
    }

    private val timing = EpisodeRenderTiming()
    private val audio = Track(C.TRACK_TYPE_AUDIO)
    private val video = Track(C.TRACK_TYPE_VIDEO)
    private val text = Track(C.TRACK_TYPE_TEXT)
    private val tracks = arrayOf<Renderer>(video, audio, text).also(timing::configure)
    private fun delayAt(ms: Long) = tracks[0].getDurationToProgressUs(51_617_000, ms * 1000)

    @Test fun audioGoesFirstWithoutChangingReadinessOrOtherRenderers() {
        assertEquals(C.TRACK_TYPE_AUDIO, tracks[0].trackType)
        assertSame(audio.capabilities, tracks[0].capabilities)
        assertSame(video, tracks[1])
        assertSame(text, tracks[2])
        assertTrue(tracks[0].isReady)
        timing.protectAudio(1000)
        audio.ready = false
        assertFalse(tracks[0].isReady)
    }

    @Test fun singleTrackAndExtensionOrdersRemainUntouched() {
        for (array in listOf<Array<Renderer>>(arrayOf(audio), arrayOf(video, text), arrayOf(audio, video),
            arrayOf(video, video, audio), arrayOf(video, audio, audio))) {
            val original = array.copyOf()
            timing.configure(array)
            assertArrayEquals(original, array)
        }
    }

    @Test fun recordedDropBurstsProtectTheNextAudioDeadlineBeforeTheUnderrun() {
        timing.droppedFrames(52_775, 50, 34_314)
        assertEquals(audio.delay, delayAt(52_776))
        timing.droppedFrames(69_067, 50, 14_655)
        assertEquals(33_000L, delayAt(69_068))
        timing.droppedFrames(71_682, 50, 2_650)
        timing.droppedFrames(72_487, 8, 805)
        assertEquals(33_000L, delayAt(72_538))
        timing.protectAudio(72_815)
        assertEquals(33_000L, delayAt(75_814))
        assertEquals(audio.delay, delayAt(75_815))
    }

    @Test fun normalOrInvalidDropReportsNeverArmFasterScheduling() {
        timing.droppedFrames(1000, 5, 150)
        timing.droppedFrames(1000, 6, 0)
        timing.droppedFrames(1000, 50, 102_481)
        assertEquals(audio.delay, delayAt(1001))
    }

    @Test fun earlierDeadlinesPausesAndEndOfStreamRemainUnderMedia3Control() {
        timing.protectAudio(1000)
        for (requested in listOf(0L, 10_000L, 33_000L, Renderer.DEFAULT_IDLE_DURATION_TO_PROGRESS_US, Long.MAX_VALUE)) {
            audio.delay = requested
            assertEquals(requested, delayAt(1100))
        }
        audio.delay = 250_000
        audio.active = false
        assertEquals(audio.delay, delayAt(1150))
        audio.active = true
        video.active = false
        assertEquals(audio.delay, delayAt(1200))
        video.active = true
        audio.ended = true
        assertEquals(audio.delay, delayAt(1300))
        audio.ended = false
        assertEquals(33_000L, delayAt(1400))
        timing.clearPressure()
        assertEquals(audio.delay, delayAt(1401))
    }

    @Test fun readinessIsReportedByTypeAndUnknownIsNotReportedAsStarvation() {
        timing.readiness(C.TRACK_TYPE_TEXT, false)
        assertTrue(timing.diagnostics(1000).contains("audioReady=null videoReady=null"))
        timing.readiness(C.TRACK_TYPE_AUDIO, false)
        timing.readiness(C.TRACK_TYPE_VIDEO, true)
        assertTrue(timing.diagnostics(1000).contains("audioReady=false videoReady=true"))
        timing.readiness(C.TRACK_TYPE_VIDEO, false)
        timing.readiness(C.TRACK_TYPE_AUDIO, true)
        assertTrue(timing.diagnostics(1001).contains("audioReady=true videoReady=false"))
    }

    @Test fun sinkGapsMeasureAcceptedBytesAndIgnoreEmptyWriteRetries() {
        val target = Sink()
        val sink = timing.observeSink(target)
        val buffer = ByteBuffer.allocateDirect(8)
        try {
            tracks.first().render(0, 1_000_000)
            target.acceptBytes = 4
            assertFalse(sink.handleBuffer(buffer, 0, 1))
            assertTrue(sink.hasPendingData())
            tracks.first().render(0, 1_100_000)
            target.acceptBytes = 0
            assertFalse(sink.handleBuffer(buffer, 0, 1))
            assertEquals(4, buffer.position())
            tracks.first().render(0, 1_280_000)
            target.pending = false
            assertFalse(sink.hasPendingData())
            tracks.first().render(0, 1_320_000)
            assertFalse(sink.hasPendingData())
            tracks.first().stop()
            assertTrue(timing.diagnostics(1350).contains("sinkEmptyAgoMs=70 renderGapMs=180 sinkInputGapMs=280"))
            assertFalse(timing.diagnostics(4281).contains("sinkEmptyAgoMs"))
            sink.flush()
            assertFalse(timing.diagnostics(1351).contains("sinkEmptyAgoMs"))
        } finally { sink.release() }
    }

    @Test fun pausedTimeIsNeverReportedAsAnAudioGap() {
        val target = Sink()
        val sink = timing.observeSink(target)
        try {
            tracks.first().render(0, 1_000_000)
            target.acceptBytes = 4
            assertTrue(sink.handleBuffer(ByteBuffer.allocateDirect(4), 0, 1))
            assertTrue(sink.hasPendingData())
            tracks.first().stop()
            audio.active = true
            tracks.first().render(0, 45_000_000)
            target.pending = false
            assertFalse(sink.hasPendingData())
            assertFalse(timing.diagnostics(45_001).contains("sinkEmptyAgoMs"))
        } finally { sink.release() }
    }

    @Test fun highDropRateDefersNewPreloadingButPreservesTheFinalWindow() {
        timing.droppedFrames(10_000, 9, 2_000)
        fun canWarm(remaining: Long, time: Long) = TvPlaybackBuffer.canWarmNext(
            remaining, remaining, 1f, fullHd = true, underPressure = timing.underPressure(time))
        assertFalse(canWarm(35_000, 11_000))
        assertTrue(canWarm(22_000, 11_000))
        assertTrue(canWarm(35_000, 13_000))
    }
}
