// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import com.hongguotv.core.LibraryDisk
import com.hongguotv.core.Series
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
class LibraryRecoveryPortTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("native-library-v1", Context.MODE_PRIVATE)
    private val next = WatchProgress(Series("22", "新剧"), "222", 1, 7400, 90000, false, 5000)

    private fun load(block: (Library) -> Unit) {
        val library = Library(context)
        try {
            library.loadAsync(onFailure = { throw it }) {}
            val deadline = System.nanoTime() + 8_000_000_000L
            while (!library.isLoaded && System.nanoTime() < deadline) {
                Thread.sleep(10)
                ShadowLooper.idleMainLooper()
            }
            assertTrue(library.isLoaded)
            block(library)
        } finally { library.close() }
    }

    @Test fun savingNewProgressKeepsOriginalPartiallyUnreadableRowsUntilExplicitClear() {
        val old = WatchProgress(Series("11", "旧剧"), "111", 0, 3400, 80000, false, 4000)
        val raw = LibraryDisk.history(listOf(old)).dropLast(1) + """,{"legacy":"partial"}]"""
        prefs.edit().putString("progress", raw).commit()
        load { assertEquals(old, it.progress("11")); it.save(next) }
        load {
            assertEquals(old, it.progress("11"))
            assertEquals(next, it.progress("22"))
            assertTrue("不能覆盖未能读取的旧数据", raw in prefs.all.values)
            it.clearHistory()
        }
        load {
            assertTrue(it.history().isEmpty())
            assertFalse(raw in prefs.all.values)
        }
    }

    @Test fun invalidFavoritesAreNotLostWhenFirstNewFavoriteIsAdded() {
        val original = "[{broken:true"
        prefs.edit().putString("favorites", original).commit()
        load { it.toggle(next.series) }
        load {
            assertTrue(it.favorite("22"))
            assertTrue(original in prefs.all.values)
        }
    }
}
