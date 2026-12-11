// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.CatalogPage
import com.hongguotv.core.Series
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class SearchPageRecoveryTest {
    @Test fun emptyPagesWithMoreAreSkippedAndRealPageIsReturned() {
        val seen = mutableListOf<Int>()
        val result = resolveSearchPage(4) { page ->
            seen += page
            CatalogPage(if (page < 6) emptyList() else listOf(Series("1", "result")), true)
        }
        assertEquals(listOf(4, 5, 6), seen)
        assertEquals(6, result.page)
        assertEquals("1", result.result.items.single().id)
    }
    @Test fun anEmptyChainIsBoundedToFiveRequestsAndCanBeContinuedManually() {
        var requests = 0
        val result = resolveSearchPage(2) { requests++; CatalogPage(emptyList(), true) }
        assertEquals(5, requests)
        assertEquals(6, result.page)
        assertTrue(result.result.hasMore)
    }
    @Test fun exhaustedPageOrNetworkFailureDoesNotSkipForward() {
        var requests = 0
        assertFalse(resolveSearchPage(1) { requests++; CatalogPage(emptyList(), false) }.result.hasMore)
        assertEquals(1, requests)
        requests = 0
        assertThrows(IOException::class.java) { resolveSearchPage(1) { requests++; throw IOException("offline") } }
        assertEquals(1, requests)
    }
    @Test fun finalPageCannotAdvanceBeyondOneHundred() {
        val seen = mutableListOf<Int>()
        val result = resolveSearchPage(99) { seen += it; CatalogPage(emptyList(), true) }
        assertEquals(listOf(99, 100), seen)
        assertEquals(100, result.page)
        assertFalse(result.result.hasMore)
    }
}
