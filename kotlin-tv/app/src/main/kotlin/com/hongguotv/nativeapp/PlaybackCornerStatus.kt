// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextClock
import android.widget.TextView

/** Non-interactive playback status; TextClock owns minute and timezone updates while attached. */
internal class PlaybackCornerStatus(context: Context, private val root: FrameLayout) {
    private fun dp(value: Int) = (value * root.resources.displayMetrics.density).toInt()

    private val clock = TextClock(context).apply {
        tag = "playback-clock"
        format12Hour = "HH:mm"
        format24Hour = "HH:mm"
        textSize = 16f
        setTextColor(Color.WHITE)
        setBackgroundColor(Color.TRANSPARENT)
        includeFontPadding = false
        setShadowLayer(dp(2).toFloat(), 0f, 0f, Color.BLACK)
        isFocusable = false
    }
    private val rate = TextView(context).apply {
        textSize = 14f
        setTextColor(Color.WHITE)
        setShadowLayer(dp(2).toFloat(), 0f, 0f, Color.BLACK)
        isFocusable = false
    }
    private val network = LinearLayout(context).apply {
        tag = "playback-network"
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
        setPadding(dp(8), dp(5), dp(8), dp(5))
        setBackgroundColor(Color.TRANSPARENT)
        addView(ProgressBar(context).apply {
            isIndeterminate = true
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(6) })
        addView(rate)
    }

    init {
        root.addView(clock, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
            topMargin = dp(4); marginStart = dp(8)
        })
        root.addView(network, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            bottomMargin = dp(20); marginEnd = dp(20)
        })
    }

    val bufferingVisible get() = network.visibility == View.VISIBLE
    fun showBuffering(label: String) { rate.text = label; network.visibility = View.VISIBLE }
    fun updateRate(label: String) { if (network.visibility == View.VISIBLE) rate.text = label }
    fun hideBuffering() { network.visibility = View.GONE }
    fun detach() { root.removeView(clock); root.removeView(network) }
}
