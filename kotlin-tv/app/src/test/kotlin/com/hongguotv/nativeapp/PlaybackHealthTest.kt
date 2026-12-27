// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.nativeapp.PlaybackHealth.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackHealthTest {
    @Test fun stalledPictureWithAdvancingAudioNeedsPersistentDecoderDrops() {
        val health = PlaybackHealth()
        repeat(10) { i ->
            assertEquals(Action.NONE, health.observe(i * 1_000L, i * 1_000L, 30_000, 1f, 28, 0))
        }
        health.reset()
        repeat(6) { i ->
            assertEquals(Action.NONE, health.observe(i * 1_000L, i * 1_000L, 30_000, 1f, 28, 4 * i))
        }
        assertEquals(Action.FROZEN, health.observe(6_000L, 6_000L, 30_000, 1f, 28, 24))
    }

    @Test fun decoderQueueCanMoveWithoutReportingAFrozenImage() {
        val health = PlaybackHealth()
        for (i in 0..20) {
            assertEquals(Action.NONE, health.observe(i * 1_000L, i * 1_000L, 30_000, 1f, 5 + i / 4, 10 * i))
        }
    }

    private fun simulate(step: Long = 700L, speed: Float = 1f, audio: Boolean = true,
        drop: Boolean = true, ahead: Long = 30_000L): PlaybackHealth.Action {
        val health = PlaybackHealth()
        return (0..8).map { i ->
            if (audio) health.audioUnderrun()
            health.observe(i * 1_000L, i * step, ahead, speed, i * 20, if (drop) i * 2 else 0)
        }.last()
    }

    @Test fun overloadRequiresThreeIndependentSymptomsAndEnoughCurrentMedia() {
        assertEquals(Action.OVERLOADED, simulate())
        assertEquals(Action.NONE, simulate(audio = false))
        assertEquals(Action.NONE, simulate(drop = false))
        assertEquals(Action.NONE, simulate(step = 980))
        assertEquals(Action.NONE, simulate(ahead = 2_000))
        assertEquals(Action.NONE, simulate(step = 500, speed = 0.5f))
        assertEquals(Action.NONE, simulate(speed = 2f, ahead = 8_000))
    }

    @Test fun completeFreezeRequiresBothClockAndFrameCounterToStop() {
        val health = PlaybackHealth()
        for (i in 0..8) assertEquals(Action.NONE, health.observe(i * 1_000L, 500, 20_000, 1f, i, 0))
        for (i in 9..13) assertEquals(Action.NONE, health.observe(i * 1_000L, 500, 20_000, 1f, 8, 0))
        assertEquals(Action.FROZEN, health.observe(14_000, 500, 20_000, 1f, 8, 0))
        assertEquals(Action.NONE, health.observe(15_000, 500, 20_000, 1f, 8, 0))
    }

    @Test fun gapsPauseSeekAndDecoderChangesDoNotCountAsPlayback() {
        val health = PlaybackHealth()
        repeat(6) { health.observe(it * 1_000L, 5_000, 50_000, 1f, 90, 3) }
        assertEquals(Action.NONE, health.observe(15_000, 5_000, 50_000, 1f, 90, 3))
        repeat(5) { health.observe(16_000 + it * 1_000L, 5_000, 50_000, 1f, 90, 3) }
        health.reset()
        assertEquals(Action.NONE, health.observe(21_000, 5_000, 50_000, 1f, 90, 3))
        assertEquals(Action.NONE, health.observe(22_000, 500, 50_000, 1f, 5, 0))
        assertEquals(Action.NONE, health.observe(23_000, 500, 50_000, 2f, 5, 0))
    }
}
