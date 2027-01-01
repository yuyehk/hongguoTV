// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

data class SeasonOption(val series: Series, val number: Int?)

/** A website title match supplies navigation, never proof of a shared season identity. */
object SeasonFamilies {
    fun keyword(current: Series): String = SeasonContinuation.searchTitle(current.title).take(80)

    private val unavailable = Regex("待上线|未上线|即将上线|即将播出|预约|预告|敬请期待")
    private val seriesId = Regex("[0-9]{1,30}")

    /** For manual navigation only. Automatic continuation still requires a confirmed link. */
    fun playable(current: Series, related: List<RelatedWork>, catalog: List<Series>): List<SeasonOption> {
        val family = SeasonContinuation.baseTitle(current.title)
        if (family.isBlank() || !seriesId.matches(current.id)) return emptyList()
        val selected = SeasonContinuation.season(current.title, current.badge, current.tags)
        val options = mutableListOf(SeasonOption(current, selected))
        val ids = mutableSetOf(current.id)
        val numbers = mutableSetOf(selected)
        fun add(series: Series, hint: String = "", upcoming: Boolean = false) {
            if (!ids.add(series.id) || upcoming || !seriesId.matches(series.id)) return
            if (unavailable.containsMatchIn(series.badge) || unavailable.containsMatchIn(series.tags)) return
            if (SeasonContinuation.baseTitle(series.title) != family) return
            val number = SeasonContinuation.season(series.title, hint, series.badge, series.tags) ?: return
            if (numbers.add(number)) options += SeasonOption(series, number)
        }
        for (row in related.sortedByDescending { it.confirmed }) add(row.series, row.season, row.upcoming)
        catalog.forEach { add(it) }
        return if (options.size <= 1) emptyList() else options.sortedBy { it.number }
    }

    fun merge(current: Series, official: List<RelatedWork>, searched: List<Series>): List<RelatedWork> {
        val family = SeasonContinuation.baseTitle(current.title)
        val matches = searched.filter {
            family.isNotBlank() && it.id.matches(Regex("[0-9]{1,30}")) &&
                it.id != current.id && SeasonContinuation.baseTitle(it.title) == family
        }.map {
            val number = SeasonContinuation.season(it.title, it.badge, it.tags)
            RelatedWork(it, number?.let { n -> "第${n}季" }.orEmpty(), false, confirmed = false)
        }
        return (official + matches).filter { it.series.id != current.id }.distinctBy { it.series.id }
            .sortedWith(compareBy<RelatedWork> {
                SeasonContinuation.season(it.series.title, it.season) ?: Int.MAX_VALUE
            }.thenBy { it.series.title }.thenBy { it.series.id })
    }
}

data class RelatedWorksPage(
    val items: List<RelatedWork>,
    val nextPage: Int?,
    val searchComplete: Boolean,
    val message: String,
)
