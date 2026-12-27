// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// 排行榜界面组件：展示榜单，转发作品点击和加载请求。

import android.app.Activity
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.*
import com.hongguotv.core.*

/** Recycled poster grid: one focus target per work, stable source ranks after filtering. */
internal class RankingScreen(
    private val activity: Activity,
    private val state: RankBrowserState,
    private val nav: List<View>,
    private val tools: TvTools,
    private val cover: (ImageView, String) -> Unit,
    private val open: (Series) -> Unit,
    private val more: (Series, View) -> Unit,
    private val load: (RankBoard, ((RankSnapshot?, String?) -> Unit)) -> Unit,
) : LinearLayout(activity) {
    private val controls = mutableListOf<TextView>()
    private val compact = resources.configuration.screenWidthDp < 780
    private val heading = label(state.board.title, if (compact) 19f else 25f)
    private val subtitle = label("", 12f, TvStyle.muted)
    private val body = LinearLayout(activity).apply { orientation = VERTICAL }
    private var filterButton: TextView
    private var refreshButton: TextView
    private var browser: ContinuousCatalogView? = null

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun label(value: String, size: Float = 16f, color: Int = TvStyle.text) =
        TextView(activity).apply {
            text = value
            textSize = size
            setTextColor(color)
            includeFontPadding = false
        }

    private fun params(w: Int = -1, h: Int = -2) = LayoutParams(w, h)

    private fun row() = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }

    private fun button(value: String, action: () -> Unit) =
        label(value, 15f).apply {
            id = View.generateViewId()
            isFocusable = true
            isClickable = true
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            val inset = dp(if (compact) 4 else 15)
            setPadding(inset, dp(10), inset, dp(10))
            minHeight = dp(42)
            fun paint() {
                setTextColor(if (isSelected) TvStyle.accent else TvStyle.text)
                background =
                    TvStyle.shape(
                        activity,
                        if (isSelected) android.graphics.Color.rgb(48, 32, 29) else TvStyle.surface,
                        if (hasFocus()) TvStyle.accent else android.graphics.Color.TRANSPARENT,
                    )
            }
            setOnFocusChangeListener { _, _ -> paint() }
            setOnClickListener { action() }
            paint()
        }

    init {
        orientation = VERTICAL
        val title = row().apply { setPadding(0, dp(8), 0, dp(8)) }
        heading.typeface = Typeface.DEFAULT_BOLD
        title.addView(heading, params(0).apply { weight = 1f })
        addView(title)
        val bar = row()
        RankBoard.entries.forEach { board ->
            val control =
                button(board.label) {
                        // 每榜独立异步：TTL 内的缓存直接渲染零请求；未缓存或过期则后台
                        // 拉取该榜，其他榜单的在途请求不受影响，切换不会让任何读取重来。
                        if (state.board == board) return@button
                        state.select(board)
                        markControls()
                        render()
                        maybeRefresh(board)
                    }
                    .apply {
                        isSelected = state.board == board
                        nextFocusUpId = nav[2].id
                    }
            bar.addView(
                control,
                params().apply {
                    width = if (compact) 0 else dp(92)
                    if (compact) weight = 1f
                    rightMargin = dp(if (compact) 4 else 8)
                },
            )
            controls += control
        }
        if (!compact) bar.addView(View(activity), params(0, 1).apply { weight = 1f })
        filterButton = button("筛选题材") { chooseTopic() }.apply { nextFocusUpId = nav[2].id }
        refreshButton = button("刷新") { maybeRefresh(state.board, force = true) }
            .apply { nextFocusUpId = nav[2].id }
        val actions = if (compact) title else bar
        if (compact) filterButton.maxWidth = dp(96)
        actions.addView(filterButton, params(-2))
        actions.addView(refreshButton, params(-2).apply { leftMargin = dp(8) })
        controls += filterButton
        controls += refreshButton
        controls.forEachIndexed { i, v ->
            v.nextFocusLeftId = controls.getOrNull(i - 1)?.id ?: v.id
            v.nextFocusRightId = controls.getOrNull(i + 1)?.id ?: v.id
        }
        addView(bar)
        subtitle.setPadding(0, dp(9), 0, dp(9))
        subtitle.maxLines = 1
        addView(subtitle)
        addView(body, params(-1, 0).apply { weight = 1f })
        markControls()
        render()
    }

    private fun markControls() {
        RankBoard.entries.forEachIndexed { i, b ->
            controls[i].isSelected = state.board == b
            controls[i].text = b.label + if (!compact && state.isRefreshing(b)) " …" else ""
            controls[i].setTextColor(if (state.board == b) TvStyle.accent else TvStyle.text)
            controls[i].background =
                TvStyle.shape(
                    activity,
                    if (state.board == b) android.graphics.Color.rgb(48, 32, 29)
                    else TvStyle.surface,
                    if (controls[i].hasFocus()) TvStyle.accent
                    else android.graphics.Color.TRANSPARENT,
                )
        }
        refreshButton.text = if (state.isRefreshing(state.board)) "读取中…" else "刷新"
        heading.text = state.board.title
        nav.forEach { it.nextFocusDownId = controls[state.board.ordinal].id }
    }

    fun start(force: Boolean, focusNav: Boolean) {
        if (focusNav) nav[2].requestFocus() else controls[state.board.ordinal].requestFocus()
        // 进入页面时 TTL 内的缓存直接展示；是否续期由状态机判断，不做模态等待。
        maybeRefresh(state.board, force = force && !state.isFresh(state.board))
        if (!state.isRefreshing(state.board) && !focusNav && state.selectedId.isNotEmpty()) browser?.enter()
    }

    /** 单一入口：按 TTL 决定是否拉取当前/目标榜单；同榜在途自动去重，跨榜并行。 */
    private fun maybeRefresh(target: RankBoard, force: Boolean = false) {
        if (!force && state.isFresh(target)) return
        if (!state.beginRefresh(target)) {
            markControls()
            return
        }
        markControls()
        if (target == state.board) {
            refreshButton.text = "读取中…"
            render()
        }
        load(target) { snapshot, error ->
            state.endRefresh(target, snapshot)
            markControls()
            if (target != state.board) return@load // 其他榜的后台完成只更新按钮状态
            refreshButton.text = "刷新"
            if (snapshot != null) {
                if (state.topic !in snapshot.topics) state.topic = ""
                render()
            } else {
                render()
                if (state.snapshots[target] == null) {
                    body.removeAllViews()
                    refreshButton.text = "重试"
                }
                subtitle.text =
                    if (state.snapshots[target] != null) "本次更新失败，保留上次榜单 · ${error.orEmpty()}"
                    else error?.takeIf(String::isNotBlank) ?: "榜单加载失败"
            }
        }
    }

    private fun chooseTopic() {
        val snapshot = state.snapshots[state.board] ?: return
        val values = listOf("") + snapshot.topics
        val labels =
            values.map {
                if (it.isEmpty()) "全部题材 · ${snapshot.items.size} 部"
                else "$it · ${snapshot.filtered(it).size} 部"
            }
        tools.chooseGrid(
            "${state.board.title} · 题材",
            labels,
            values.indexOf(state.topic),
            filterButton,
        ) { i ->
            state.filter(values[i])
            render()
        }
    }

    private fun render() {
        val enterRows = browser?.grid?.hasFocus() == true
        browser?.close()
        body.removeAllViews()
        val snapshot = state.snapshots[state.board]
        filterButton.text = state.topic.ifBlank { "筛选题材" }
        filterButton.isEnabled = snapshot != null
        val all = snapshot?.filtered(state.topic).orEmpty()
        subtitle.text = snapshot?.let {
            listOf(it.ranking.updatedText.substringBefore('·'), "${all.size} 部")
                .filter(String::isNotBlank).joinToString(" · ")
        }.orEmpty()
        // 静默续期：旧榜单继续展示，只在状态行末尾提示后台更新。
        if (snapshot != null && state.isRefreshing(state.board))
            subtitle.text = subtitle.text.toString() + "  ·  正在后台更新…"
        if (all.isEmpty()) {
            browser = null
            if (snapshot == null) {
                body.addView(ProgressBar(activity), params(dp(42), dp(42)).apply { gravity = Gravity.CENTER_HORIZONTAL })
            } else body.addView(label("暂无作品", 17f, TvStyle.muted))
            controls.forEach { it.nextFocusDownId = it.id }
            return
        }
        val saved = state.selectedId
        val list =
            ContinuousCatalogView(
                activity,
                6,
                controls[state.board.ordinal],
                { item, recycled ->
                    val card = recycled as? CatalogPosterCard ?: CatalogPosterCard(activity)
                    card.show(item, snapshot?.ranking?.positions?.get(item.id))
                    cover(card.image, item.cover)
                    card
                },
                { state.selectedId = it.id },
                {
                    state.selectedId = it.id
                    open(it)
                },
                { item, anchor ->
                    state.selectedId = item.id
                    more(item, anchor)
                },
                {},
            )
        browser = list
        body.addView(list, params(-1, 0).apply { weight = 1f })
        list.show(
            all,
            false,
            saved.takeIf { it.isNotBlank() }?.let { ContinuousCatalogView.Position(it, 0) },
        )
        controls.forEach { it.nextFocusDownId = list.grid.id }
        if (enterRows) list.enter()
    }
}
