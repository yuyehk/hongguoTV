// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.junit.Assert.*
import org.junit.Test

class PlaybackStallGuardTest {
    private val none = PlaybackStallGuard.Action.NONE
    @Test fun retainedOldFrameRetriesOnlyAfterTwentySecondsAndOnlyOnce() {
        val guard = PlaybackStallGuard()
        assertEquals(none, guard.observe(0, 0, 5000, false, true))
        assertEquals(none, guard.observe(19999, 0, 5000, false, true))
        assertEquals(PlaybackStallGuard.Action.RETRY_FIRST_FRAME, guard.observe(20000, 0, 5000, false, true))
        guard.beginEpisode(resetRetry = false)
        assertEquals(none, guard.observe(21000, 0, 5000, false, true))
        assertEquals(PlaybackStallGuard.Action.FIRST_FRAME_FAILED, guard.observe(41000, 0, 5000, false, true))
        guard.beginEpisode()
        assertEquals(none, guard.observe(42000, 0, 5000, false, true))
        assertEquals(PlaybackStallGuard.Action.RETRY_FIRST_FRAME, guard.observe(62000, 0, 5000, false, true))
    }
    @Test fun advancingRenderedFramesAndPlayheadConfirmPlaybackWithoutCallback() {
        val guard = PlaybackStallGuard(); val decoder = Any()
        assertEquals(none, guard.observe(0, 100, 5000, false, true, decoder, 1))
        assertEquals(PlaybackStallGuard.Action.FRAME_CONFIRMED,
            guard.observe(1000, 1100, 6000, false, true, decoder, 31))
        assertFalse(guard.waitingForFirstFrame)
        assertEquals(none, guard.observe(60000, 60100, 70000, false, true, decoder, 1801))
    }
    @Test fun audioClockOrDecoderReplacementAloneDoesNotCountAsVideoProgress() {
        val guard = PlaybackStallGuard()
        assertEquals(none, guard.observe(0, 0, 5000, false, true, Any(), 0))
        assertEquals(none, guard.observe(1000, 1000, 5000, false, true, Any(), 100))
        assertTrue(guard.waitingForFirstFrame)
        assertEquals(PlaybackStallGuard.Action.RETRY_FIRST_FRAME,
            guard.observe(20000, 20000, 5000, false, true, null, 0))
    }
    @Test fun growingBufferRestartsFirstFrameClockInsteadOfFalseTimeout() {
        val guard = PlaybackStallGuard()
        assertEquals(none, guard.observe(0, 0, 0, true, true))
        assertEquals(none, guard.observe(19000, 0, 3000, true, true))
        assertEquals(none, guard.observe(20000, 0, 3000, true, true))
        assertEquals(PlaybackStallGuard.Action.RETRY_FIRST_FRAME, guard.observe(39000, 0, 3000, true, true))
    }
    @Test fun inactiveModalSeekPauseAndBackgroundDoNotAccumulateTime() {
        val guard = PlaybackStallGuard()
        assertEquals(none, guard.observe(0, 0, 0, true, true))
        assertEquals(none, guard.observe(19000, 0, 0, true, false))
        assertEquals(none, guard.observe(90000, 0, 0, true, true))
        guard.suspendObservation()
        assertEquals(none, guard.observe(180000, 0, 0, true, true))
        assertEquals(PlaybackStallGuard.Action.RETRY_FIRST_FRAME, guard.observe(200000, 0, 0, true, true))
    }
    @Test fun stalledBufferAfterFirstFrameIsReportedAtRetainedPosition() {
        val guard = PlaybackStallGuard(); guard.rendered()
        assertEquals(none, guard.observe(0, 52000, 52000, true, true))
        assertEquals(none, guard.observe(19000, 52000, 53000, true, true))
        assertEquals(none, guard.observe(20000, 52000, 53000, true, true))
        assertEquals(PlaybackStallGuard.Action.BUFFER_STALLED, guard.observe(39000, 52000, 53000, true, true))
        assertEquals(none, guard.observe(40000, 52000, 53000, true, true))
    }
    @Test fun bufferObservationResetsWhenReadyOrPlaybackPositionChanges() {
        val guard = PlaybackStallGuard(); guard.rendered()
        assertEquals(none, guard.observe(0, 10000, 10000, true, true))
        assertEquals(none, guard.observe(19000, 11000, 10000, true, true))
        assertEquals(none, guard.observe(20000, 11000, 10000, false, true))
        assertEquals(none, guard.observe(40000, 11000, 10000, true, true))
        assertEquals(PlaybackStallGuard.Action.BUFFER_STALLED, guard.observe(60000, 11000, 10000, true, true))
    }
}
