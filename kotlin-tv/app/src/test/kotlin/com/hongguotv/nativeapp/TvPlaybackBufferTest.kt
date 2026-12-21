// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class TvPlaybackBufferTest {
    @Test fun episodeFactoryKeepsMedia3ClockAndVideoDecoderWithAudioFirst() {
        val factory = TvPlaybackBuffer.renderers(RuntimeEnvironment.getApplication(), EpisodeRenderTiming())
        val renderers = factory.createRenderers(Handler(Looper.getMainLooper()),
            object : VideoRendererEventListener {}, object : AudioRendererEventListener {}, {}, {})
        try {
            assertEquals(C.TRACK_TYPE_AUDIO, renderers.first().trackType)
            assertNotNull(renderers.first().mediaClock)
            assertTrue(renderers[1] is MediaCodecVideoRenderer)
            assertEquals(1, renderers.count { it.trackType == C.TRACK_TYPE_AUDIO })
            assertEquals(1, renderers.count { it.trackType == C.TRACK_TYPE_VIDEO })
            assertTrue(renderers.any { it.trackType == C.TRACK_TYPE_TEXT })
        } finally {
            renderers.forEach { it.release() }
        }
    }

    @Test fun warmingProtectsCurrentPlaybackAndAvoidsExpiringBeforeTransition() {
        assertFalse(TvPlaybackBuffer.canWarmNext(150_000, 30_000, 1f))
        assertFalse(TvPlaybackBuffer.canWarmNext(60_000, 6_000, 1f))
        assertTrue(TvPlaybackBuffer.canWarmNext(60_000, 15_000, 1f))
        assertFalse(TvPlaybackBuffer.canWarmNext(60_000, 15_000, 2f))
        assertTrue(TvPlaybackBuffer.canWarmNext(150_000, 30_000, 2f))
        assertTrue(TvPlaybackBuffer.canWarmNext(4_000, 4_000, 1f))
        assertFalse(TvPlaybackBuffer.canWarmNext(4_000, 1_000, 1f))
    }

    @Test fun fullHdWarmupWaitsForHeadroomAndUsesWallClockAtEachSpeed() {
        for (speed in listOf(0.5f, 1f, 2f)) {
            fun warm(seconds: Int, buffered: Int, pressure: Boolean = false) =
                TvPlaybackBuffer.canWarmNext((seconds * 1000 * speed).toLong(),
                    (buffered * 1000 * speed).toLong(), speed, fullHd = true, underPressure = pressure)
            assertFalse(warm(80, 80))
            assertFalse(warm(45, 24))
            assertTrue(warm(45, 25))
            assertFalse(warm(30, 30, pressure = true))
            assertTrue(warm(22, 12, pressure = true))
            assertFalse(warm(18, 4, pressure = true))
            assertTrue(warm(4, 4, pressure = true))
            assertFalse(warm(0, 0))
        }
    }

    @Test fun directAdapterIsOnlyForPlainSoftwareAacOnNewAndroid() {
        val aac = androidx.media3.common.MimeTypes.AUDIO_AAC
        assertTrue(TvPlaybackBuffer.useSynchronousAac(31, aac, true, false))
        assertFalse(TvPlaybackBuffer.useSynchronousAac(30, aac, true, false))
        assertFalse(TvPlaybackBuffer.useSynchronousAac(34, aac, false, false))
        assertFalse(TvPlaybackBuffer.useSynchronousAac(34, aac, true, true))
        assertFalse(TvPlaybackBuffer.useSynchronousAac(34, "video/hevc", true, false))
        assertFalse(TvPlaybackBuffer.useSynchronousAac(34, "audio/eac3", true, false))
    }

    @Test fun decoderStarvationDoesNotEvictAReadySuccessor() {
        assertFalse(TvPlaybackBuffer.shouldYieldNext(79_855, 27_213, 1f))
        assertFalse(TvPlaybackBuffer.shouldYieldNext(2_206, 2_206, 1f))
        assertTrue(TvPlaybackBuffer.shouldYieldNext(80_000, 2_000, 1f))
        assertTrue(TvPlaybackBuffer.shouldYieldNext(80_000, 7_000, 2f))
        assertTrue(TvPlaybackBuffer.shouldYieldNext(-1, 0, 1f))
    }

    @Test fun primaryLoadingAlwaysKeepsTheRegularMedia3Limits() {
        assertTrue(TvPlaybackBuffer.withinQueueBudget(0, 40_000_000, 1f))
        assertTrue(TvPlaybackBuffer.withinQueueBudget(10_000_000, 25_000_000, 1f))
        assertTrue(TvPlaybackBuffer.withinQueueBudget(androidx.media3.common.C.TIME_UNSET, 0, 1f))
    }

    @Test fun queuedPeriodBudgetExcludesTheCurrentEpisodeAndExpandsNearTheBoundary() {
        fun permits(remaining: Int, queued: Int, speed: Float = 1f) = TvPlaybackBuffer.withinQueueBudget(
            -remaining * 1_000_000L, (remaining + queued) * 1_000_000L, speed)
        assertTrue(permits(40, 2))
        assertFalse(permits(40, 3))
        assertTrue(permits(12, 11))
        assertFalse(permits(12, 12))
        assertTrue(permits(35, 5, 2f))
        assertFalse(permits(35, 6, 2f))
        assertTrue(permits(20, 20, 2f))
        assertFalse(permits(20, 24, 2f))
        assertFalse(permits(10, 3, 0.5f))
    }

    @Test fun successorStopsLoadingAtTheSharedPlaybackMemoryBudget() {
        val control=TvPlaybackBuffer.create()
        val player=PlayerId("budget-fixture")
        control.onPrepared(player)
        val allocator=control.getAllocator(player)
        val blocks=mutableListOf<androidx.media3.exoplayer.upstream.Allocation>()
        try {
            assertTrue(control.shouldContinuePreloading(player,Timeline.EMPTY,MediaSource.MediaPeriodId("queued"),0))
            assertFalse(control.shouldContinuePreloading(player,Timeline.EMPTY,MediaSource.MediaPeriodId("queued"),
                TvPlaybackBuffer.NEXT_DURATION_US))
            while(allocator.totalBytesAllocated < TvPlaybackBuffer.TARGET_BYTES) blocks += allocator.allocate()
            assertFalse(control.shouldContinuePreloading(player,Timeline.EMPTY,MediaSource.MediaPeriodId("queued"),0))
        } finally {
            blocks.forEach(allocator::release)
            control.onReleased(player)
        }
    }
}
