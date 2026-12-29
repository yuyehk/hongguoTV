// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.text.TextUtils
import android.view.Gravity
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** Measure inside the dialog, including when its bounds change without an Activity restart. */
internal class LoginQrPanel(context: Context, bitmap: Bitmap, cancel: () -> Unit) : LinearLayout(context) {
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private val image = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        setImageDrawable(BitmapDrawable(resources, bitmap).apply { isFilterBitmap = false })
        setBackgroundColor(Color.WHITE)
        contentDescription = "登录二维码"
    }
    private val title = TextView(context).apply {
        text = "红果 App 扫码登录"
        textSize = 17f
        gravity = Gravity.CENTER
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(TvStyle.text)
    }
    private val actions = LinearLayout(context).apply {
        gravity = Gravity.CENTER
        addView(title, LayoutParams(-2, -2))
        addView(Button(context).apply {
            text = "取消"
            minWidth = dp(72)
            minHeight = dp(48)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setTextColor(TvStyle.text)
            background = TvStyle.card(context, false)
            setOnFocusChangeListener { view, focused -> view.background = TvStyle.card(context, focused) }
            setOnClickListener { cancel() }
        }, LayoutParams(-2, -2))
    }

    init {
        gravity = Gravity.CENTER
        setBackgroundColor(TvStyle.surface)
        addView(image, LayoutParams(-2, -2))
        addView(actions, LayoutParams(-2, -2))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        fun limit(spec: Int, fallback: Int) =
            if (MeasureSpec.getMode(spec) == MeasureSpec.UNSPECIFIED) fallback else MeasureSpec.getSize(spec)
        val width = limit(widthMeasureSpec, resources.displayMetrics.widthPixels)
        val height = limit(heightMeasureSpec, resources.displayMetrics.heightPixels)
        val edge = minOf(dp(16), minOf(width, height) / 16)
        setPadding(edge, edge, edge, edge)
        val w = (width - edge * 2).coerceAtLeast(1)
        val h = (height - edge * 2).coerceAtLeast(1)
        val beside = w >= h + dp(120)
        orientation = if (beside) HORIZONTAL else VERTICAL
        actions.orientation = if (beside) VERTICAL else HORIZONTAL
        actions.setPadding(if (beside) edge else 0, if (beside) 0 else edge, 0, 0)
        // Reserve space for the cancel action even with a large system font.
        val labelLimit = if (beside) dp(192) else (w - dp(96)).coerceAtLeast(1)
        if (title.maxWidth != labelLimit) title.maxWidth = labelLimit
        title.setPadding(0, 0, if (beside) 0 else edge, if (beside) edge else 0)
        actions.measure(
            MeasureSpec.makeMeasureSpec(if (beside) minOf(w / 2, dp(212)) else w, MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.AT_MOST),
        )
        val side = minOf(dp(480), if (beside) w - actions.measuredWidth else w,
            if (beside) h else h - actions.measuredHeight).coerceAtLeast(1)
        val quiet = minOf(dp(12), side / 20)
        image.setPadding(quiet, quiet, quiet, quiet)
        image.layoutParams.apply { this.width = side; this.height = side }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
