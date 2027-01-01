// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/** Short-lived, per-repository snapshots. No cookies, account data or app cursors. */
internal class SearchCache<T>(private val clock: () -> Long, private val capacity: Int) {
    private data class Entry<T>(val at: Long, val value: T)
    private val entries = LinkedHashMap<String, Entry<T>>(capacity, 0.75f, true)

    @Synchronized fun get(key: String): T? {
        RequestScope.ensureActive()
        val hit = entries[key] ?: return null
        if (clock() - hit.at in 0L until 30_000L) return hit.value
        entries.remove(key)
        return null
    }

    @Synchronized fun put(key: String, value: T) {
        RequestScope.ensureActive()
        entries[key] = Entry(clock(), value)
        if (entries.size > capacity) entries.remove(entries.keys.first())
    }

    @Synchronized fun remove(key: String) { entries.remove(key) }
}
