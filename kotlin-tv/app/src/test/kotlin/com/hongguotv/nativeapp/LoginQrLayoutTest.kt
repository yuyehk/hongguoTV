// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w640dp-h360dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class LoginQrLayoutTest {
    private fun children(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { children(view.getChildAt(it)) } else emptyList()

    @Test fun oneLoginSessionFitsNarrowLandscapePortraitAndTvAndCancelsCleanly() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val host = activity.get()
        host.getSharedPreferences("cloud_account_secure", 0).edit().clear().commit()
        val png = ByteArrayOutputStream().apply {
            Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, this)
        }
        val encoded = Base64.getEncoder().encodeToString(png.toByteArray())
        val requests = AtomicInteger()
        val polls = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val data = when (chain.request().url.encodedPath) {
                "/passport/web/get_qrcode/" -> {
                    requests.incrementAndGet()
                    """{"token":"fixture","qrcode":"$encoded","expire_time":120}"""
                }
                "/passport/web/check_qrconnect/" -> {
                    polls.incrementAndGet()
                    """{"status":"waiting"}"""
                }
                else -> error("Unexpected call")
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"message":"success","data":$data}""".toResponseBody()).build()
        }.build()
        val account = AccountController(host, {}, AccountStore(host), client)
        val worker = AccountController::class.java.getDeclaredField("worker").apply { isAccessible = true }
            .get(account) as ExecutorService
        fun drain() {
            worker.submit {}.get(8, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
        }
        try {
            drain()
            account.show()
            val menu = ShadowAlertDialog.getLatestAlertDialog().listView
            menu.performItemClick(null, 0, menu.adapter.getItemId(0))
            ShadowLooper.idleMainLooper()
            drain()
            val dialog = ShadowDialog.getLatestDialog()
            assertTrue(dialog.isShowing)
            val decor = dialog.window!!.decorView
            val image = children(decor).filterIsInstance<ImageView>().single { it.drawable is BitmapDrawable }
            val original = image.drawable
            val cancel = children(decor).filterIsInstance<TextView>().single { it.text == "取消" }
            fun checkFit(width: Int, height: Int): Int {
                val axis = if (width > height) "land" else "port"
                RuntimeEnvironment.setQualifiers("w${width}dp-h${height}dp-$axis-mdpi")
                ShadowLooper.idleMainLooper()
                decor.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                decor.layout(0, 0, width, height)
                assertSame(original, image.drawable)
                assertEquals(image.width, image.height)
                assertTrue("QR too small in $width x $height", image.width >= minOf(width, height) / 2)
                assertTrue(image.scaleType != ImageView.ScaleType.CENTER_CROP && image.scaleType != ImageView.ScaleType.FIT_XY)
                // Robolectric's global visible rect still uses the initial WindowManager
                // frame. Check every clipping ancestor up to the measured dialog instead.
                fun bounds(target: View): Rect {
                    val rect = Rect(0, 0, target.width, target.height)
                    var child = target
                    while (child !== decor) {
                        val parent = child.parent as ViewGroup
                        rect.offset(child.left - parent.scrollX, child.top - parent.scrollY)
                        assertEquals(View.VISIBLE, child.visibility)
                        assertTrue("$target clipped by $parent at $width x $height ($rect)",
                            Rect(0, 0, parent.width, parent.height).contains(rect))
                        child = parent
                    }
                    return rect
                }
                assertTrue("Cancel must remain tappable", cancel.width >= 48 && cancel.height >= 48)
                assertFalse(Rect.intersects(bounds(image), bounds(cancel)))
                return image.width
            }
            val short = checkFit(576, 268)
            val portrait = checkFit(320, 680)
            assertTrue(portrait > short)
            val tv = checkFit(960, 540)
            assertTrue(tv > portrait)
            assertEquals(short, checkFit(576, 268))
            RuntimeEnvironment.setFontScale(1.5f)
            checkFit(280, 360)
            checkFit(640, 320)
            ShadowLooper.idleMainLooper(1600, TimeUnit.MILLISECONDS)
            drain()
            assertEquals(1, requests.get())
            assertEquals(1, polls.get())
            assertTrue(account.showing)
            cancel.performClick()
            ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
            drain()
            assertFalse(account.showing)
            assertEquals(1, polls.get())
        } finally {
            RuntimeEnvironment.setFontScale(1f)
            account.destroy()
            activity.pause().stop().destroy()
        }
    }
}
