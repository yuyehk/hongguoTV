// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.CatalogPage
import com.hongguotv.core.RequestScope

internal data class ResolvedSearchPage(val page: Int, val result: CatalogPage)
/** Keep cursor-only pages reachable without an unbounded background search. */
internal fun resolveSearchPage(start: Int, fetch: (Int) -> CatalogPage): ResolvedSearchPage {
    var page = start.coerceIn(1, 100)
    repeat(5) { attempt ->
        RequestScope.ensureActive()
        val result = fetch(page)
        if (page == 100) return ResolvedSearchPage(page, result.copy(hasMore = false))
        if (result.items.isNotEmpty() || !result.hasMore || attempt == 4)
            return ResolvedSearchPage(page, result)
        page++
    }
    error("Unreachable bounded search")
}
