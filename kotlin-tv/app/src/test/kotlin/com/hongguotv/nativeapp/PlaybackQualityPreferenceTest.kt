// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class PlaybackQualityPreferenceTest {
    private fun withLoadedLibrary(block: (Library) -> Unit) {
        val library = Library(RuntimeEnvironment.getApplication())
        try {
            library.loadAsync(onFailure = { throw it }) {}
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!library.isLoaded && System.nanoTime() < deadline) {
                Thread.sleep(10)
                ShadowLooper.idleMainLooper()
            }
            assertTrue(library.isLoaded)
            block(library)
        } finally { library.close() }
    }

    @Test fun fullHdIsDefaultAndChoosingItAgainSurvivesRestart() {
        withLoadedLibrary {
            assertEquals(1080, it.maxQuality)
            it.maxQuality = 720
            it.maxQuality = 1080
        }
        withLoadedLibrary {
            assertEquals(1080, it.maxQuality)
        }
    }

    @Test fun importingOnlyHistoryPreservesManualChoice() {
        withLoadedLibrary {
            val fullHd = it.snapshot()
            it.maxQuality = 720
            it.restore(fullHd, restoreSettings = false)
        }
        withLoadedLibrary { assertEquals(720, it.maxQuality) }
    }
}
