// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// 剧集选择面板：组织选集界面，并将选择结果交回播放流程。

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.Window
import android.widget.*
import com.hongguotv.core.SeasonOption
import com.hongguotv.core.Series

/** A remote-accessible side panel; selecting a number is the only action that changes episodes. */
class EpisodePanel(
    private val activity: Activity,
    private var count: Int,
    private var current: Int,
    private val locate: (Int, View, (Int) -> Unit) -> Unit,
    private val select: (Int) -> Unit,
    private val closed: () -> Unit,
    private var lastWatched: Int? = null,
    private var lastCompleted: Boolean = false,
) {
    private val dialog = Dialog(activity)
    private var group = current / 20
    private var focused = current
    private var seasons = emptyList<SeasonOption>()
    private var selectedSeason = ""
    private var chooseSeason: (Series) -> Unit = {}
    private var pending: String? = null
    private var spinner: ProgressBar? = null
    private val tabs = mutableMapOf<String, TextView>()
    internal val showing get() = dialog.isShowing

    internal fun seasons(options: List<SeasonOption>, selected: String, choose: (Series) -> Unit) {
        if (options.isEmpty() || options == seasons) return
        seasons = options
        selectedSeason = selected
        chooseSeason = choose
        if (showing) render()
    }

    internal fun loading(id: String?) {
        pending = id
        spinner?.visibility = if (id == null) View.GONE else View.VISIBLE
        tabs.forEach { (key, view) -> view.alpha = if (key == id) .6f else 1f }
    }

    internal fun episodes(id: String, size: Int, playing: Int, target: Int, watched: Int?, completed: Boolean) {
        selectedSeason = id
        pending = null
        count = size
        current = playing
        focused = target.coerceIn(0, count - 1)
        group = focused / 20
        lastWatched = watched
        lastCompleted = completed
        render()
    }

    private fun dp(n: Int) = (n * activity.resources.displayMetrics.density).toInt()

    private fun label(value: String, size: Float = 17f) =
        TextView(activity).apply {
            text = value
            textSize = size
            setTextColor(TvStyle.text)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }

    private fun button(value: String, active: Boolean = false, action: () -> Unit) =
        label(value, 16f).apply {
            id = View.generateViewId()
            gravity = Gravity.CENTER
            minHeight = dp(46)
            isFocusable = true
            isFocusableInTouchMode = false
            fun paint(focus: Boolean) {
                background =
                    GradientDrawable().apply {
                        setColor(
                            if (focus) TvStyle.accent
                            else if (active) Color.rgb(61, 39, 34) else TvStyle.surface
                        )
                        cornerRadius = dp(6).toFloat()
                    }
            }
            paint(false)
            setOnFocusChangeListener { _, hasFocus -> paint(hasFocus) }
            setOnClickListener { action() }
        }

    fun show() {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setOnDismissListener { closed() }
        render()
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        val host = activity.findViewById<View>(android.R.id.content)
        val display = activity.resources.displayMetrics
        resize(host.width.takeIf { it > 0 } ?: display.widthPixels,
            host.height.takeIf { it > 0 } ?: display.heightPixels)
    }

    internal fun resize(widthPx: Int, heightPx: Int) {
        if (!dialog.isShowing || widthPx <= 0 || heightPx <= 0) return
        val window = dialog.window ?: return
        val narrow = widthPx < dp(600)
        window.attributes = window.attributes.apply {
            gravity = if (narrow) Gravity.CENTER else Gravity.END or Gravity.CENTER_VERTICAL
            x = if (narrow) 0 else widthPx / 20
            width = minOf(dp(520), if (narrow) widthPx - widthPx / 16 else widthPx * 4 / 5)
            height = heightPx * 9 / 10
        }
    }

    fun dismiss() = dialog.dismiss()

    private fun seasonRow(close: TextView, jump: TextView): View {
        tabs.clear()
        val row = LinearLayout(activity)
        val scroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
        }
        val strip = LinearLayout(activity)
        scroll.addView(strip)
        row.addView(scroll, LinearLayout.LayoutParams(0, -2, 1f))
        spinner = ProgressBar(activity, null, android.R.attr.progressBarStyleSmall).apply {
            isIndeterminate = true
            visibility = if (pending == null) View.GONE else View.VISIBLE
            row.addView(this, LinearLayout.LayoutParams(dp(32), dp(32)).apply {
                gravity = Gravity.CENTER_VERTICAL
            })
        }
        for ((series, number) in seasons) {
            val active = series.id == selectedSeason
            val name = number?.let { "第${it}季" } ?: "本季"
            val tab = button(name, active) {
                if (pending != series.id && (!active || pending != null)) chooseSeason(series)
            }.apply {
                isSelected = active
                setSingleLine()
                minWidth = dp(76)
                contentDescription = series.title
                nextFocusDownId = if (tabs.isEmpty()) close.id else jump.id
                nextFocusUpId = id
            }
            tabs[series.id] = tab
            strip.addView(tab, LinearLayout.LayoutParams(-2, -2).apply {
                setMargins(dp(3), dp(2), dp(3), dp(2))
            })
        }
        val buttons = tabs.values.toList()
        buttons.forEachIndexed { index, tab ->
            tab.nextFocusLeftId = buttons.getOrNull(index - 1)?.id ?: tab.id
            tab.nextFocusRightId = buttons.getOrNull(index + 1)?.id ?: tab.id
        }
        val active = tabs[selectedSeason] ?: buttons.first()
        close.nextFocusUpId = active.id
        jump.nextFocusUpId = active.id
        scroll.post {
            if (scroll.isAttachedToWindow && !scroll.hasFocus())
                scroll.scrollTo((active.left + active.width / 2 - scroll.width / 2).coerceAtLeast(0), 0)
        }
        return row
    }

    private fun render() {
        val content =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                setBackgroundColor(TvStyle.background)
            }
        val actions = LinearLayout(activity)
        val close = button("关闭") { dismiss() }
        lateinit var jump: TextView
        jump =
            button("跳转集数") {
                if (pending == null) locate(focused, jump) { target ->
                    focused = target
                    group = target / 20
                    render()
                }
            }
        listOf(close, jump).forEach {
            actions.addView(
                it,
                LinearLayout.LayoutParams(0, -2, 1f).apply {
                    setMargins(dp(3), dp(3), dp(3), dp(3))
                },
            )
        }
        if (seasons.size > 1) content.addView(seasonRow(close, jump))
        content.addView(actions)
        val paging = LinearLayout(activity)
        val previous =
            button("‹ 上一组") {
                    if (pending != null) return@button
                    group--
                    focused = group * 20
                    render()
                }
                .apply {
                    isEnabled = group > 0
                    isFocusable = isEnabled
                    alpha = if (isEnabled) 1f else .4f
                }
        val next =
            button("下一组 ›") {
                    if (pending != null) return@button
                    group++
                    focused = group * 20
                    render()
                }
                .apply {
                    isEnabled = (group + 1) * 20 < count
                    isFocusable = isEnabled
                    alpha = if (isEnabled) 1f else .4f
                }
        listOf(previous, next).forEach {
            paging.addView(
                it,
                LinearLayout.LayoutParams(0, -2, 1f).apply {
                    setMargins(dp(3), dp(3), dp(3), dp(3))
                },
            )
        }
        if (count > 20) content.addView(paging)
        val scroll = ScrollView(activity)
        val grid = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(grid)
        content.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val cells = mutableListOf<TextView>()
        (group * 20 until minOf((group + 1) * 20, count)).toList().chunked(5).forEach { indexes ->
            val row = LinearLayout(activity)
            indexes.forEach { index ->
                val cell =
                    button(
                        "${index+1}" +
                            when {
                                index == current -> " · 当前"
                                index == lastWatched -> if (lastCompleted) " · 已看" else " · 上次"
                                else -> ""
                            },
                        index == current,
                    ) {
                        if (pending == null) select(index)
                    }
                cell.contentDescription = "第 ${index+1} 集" + (if (index == current) "，当前播放" else "")
                row.addView(
                    cell,
                    LinearLayout.LayoutParams(0, -2, 1f).apply {
                        setMargins(dp(3), dp(3), dp(3), dp(3))
                    },
                )
                cells += cell
            }
            repeat(5 - indexes.size) {
                row.addView(Space(activity), LinearLayout.LayoutParams(0, 1, 1f))
            }
            grid.addView(row)
        }
        cells.forEachIndexed { i, cell ->
            cell.nextFocusLeftId = cells[if (i % 5 == 0) i else i - 1].id
            cell.nextFocusRightId = cells[if (i % 5 == 4 || i == cells.lastIndex) i else i + 1].id
            cell.nextFocusUpId =
                if (i >= 5) cells[i - 5].id
                else if (i < 3 && previous.isFocusable) previous.id
                else if (next.isFocusable) next.id else jump.id
            cell.nextFocusDownId =
                cells[
                        if (i + 5 < cells.size) i + 5
                        else if (i / 5 < cells.lastIndex / 5) cells.lastIndex else i]
                    .id
        }
        previous.nextFocusUpId = close.id
        next.nextFocusUpId = jump.id
        previous.nextFocusDownId = cells.first().id
        next.nextFocusDownId = cells[minOf(4, cells.lastIndex)].id
        close.nextFocusDownId = if (previous.isFocusable) previous.id else cells.first().id
        jump.nextFocusDownId =
            if (next.isFocusable) next.id else cells[minOf(4, cells.lastIndex)].id
        close.nextFocusLeftId = close.id
        close.nextFocusRightId = jump.id
        jump.nextFocusLeftId = close.id
        jump.nextFocusRightId = jump.id
        dialog.setContentView(content)
        cells[(focused - group * 20).coerceIn(0, cells.lastIndex)].requestFocus()
    }
}
