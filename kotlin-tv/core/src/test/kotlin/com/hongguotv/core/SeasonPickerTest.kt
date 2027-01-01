// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.*
import org.junit.Test

class SeasonPickerTest {
    @Test fun manualPickerSortsNumberedSiblingsAndRespectsOfficialAvailability() {
        val current = Series("2", "云海第二季")
        val related = listOf(
            RelatedWork(Series("4", "云海第四季"), "", upcoming = true),
            RelatedWork(Series("1", "云海"), "第1季", upcoming = false),
            RelatedWork(Series("8", "云海第六季"), "第七季", upcoming = false),
        )
        val catalog = listOf(Series("10", "云海第十季"), Series("4", "云海第四季"),
            Series("5", "云海第五季", badge = "预约"), Series("3", "云海第３季"),
            Series("9", "云海之外第九季"), Series("100", "云海第一季"),
            Series("x", "云海第七季"), Series("12", "云海第二季"))
        val rows = SeasonFamilies.playable(current, related, catalog)
        assertEquals(listOf(1, 2, 3, 10), rows.map { it.number })
        assertEquals(listOf("1", "2", "3", "10"), rows.map { it.series.id })
        assertNull(SeasonContinuation.next(current, SeasonFamilies.merge(current, related, catalog)))
    }

    @Test fun singleOrUnrelatedTitlesNeverShowAnExtraRow() {
        val current = Series("2", "云海")
        assertTrue(SeasonFamilies.playable(current, emptyList(), listOf(current,
            Series("99", "云海"), Series("3", "云海之后第三季"))).isEmpty())
        val rows = SeasonFamilies.playable(current, emptyList(), listOf(Series("3", "云海第三季")))
        assertEquals(listOf(null, 3), rows.map { it.number })
    }

    @Test fun primaryCacheIsBoundedAndExplicitRefreshAndCancellationAreRespected() {
        var now = 0L
        val cache = SearchCache<String>({ now }, 2)
        cache.put("云", "1")
        cache.put("山", "2")
        assertEquals("1", cache.get("云"))
        cache.put("海", "3")
        assertNull(cache.get("山"))
        cache.remove("云")
        assertNull(cache.get("云"))
        val scope = RequestScope()
        scope.run {
            scope.cancel()
            assertThrows(java.io.IOException::class.java) { cache.put("河", "4") }
        }
        assertNull(cache.get("河"))
        now = 30_000
        assertNull(cache.get("海"))
    }
}
