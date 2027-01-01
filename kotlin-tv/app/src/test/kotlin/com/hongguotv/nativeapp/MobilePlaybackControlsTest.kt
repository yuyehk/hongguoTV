// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.Instrumentation
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.hongguotv.core.Detail
import com.hongguotv.core.Series
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper

/**
 * Input regression only: the real playback screen is built, but media resolution never runs.
 * Speed-dialog selection, narrow-screen scrolling and cross-row DPAD navigation are covered by
 * Android instrumentation: LEGACY graphics cannot reproduce their window and text geometry.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w640dp-h360dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MobilePlaybackControlsTest {
    private fun field(target: Any, name: String) = target.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun get(target: Any, name: String): Any? = field(target, name).get(target)
    private fun views(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()

    /** Keeping work pending exercises controls during resolution without network or synthetic video. */
    private class PendingExecutor : AbstractExecutorService() {
        private val queued = mutableListOf<Runnable>()
        private var stopped = false
        override fun execute(command: Runnable) { check(!stopped); queued += command }
        fun runLatest() {
            val next = queued.removeAt(queued.lastIndex)
            next.run()
            (next as? Future<*>)?.get(5, TimeUnit.SECONDS)
        }
        override fun shutdown() { stopped = true }
        override fun shutdownNow(): MutableList<Runnable> {
            stopped = true
            queued.forEach { (it as? Future<*>)?.cancel(true) }
            return queued.toMutableList().also { queued.clear() }
        }
        override fun isShutdown() = stopped
        override fun isTerminated() = stopped
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = stopped
    }

    private inner class PlaybackScreen(autoplay: Boolean = true, touch: Boolean = true) : AutoCloseable {
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity: MainActivity
        val player: ExoPlayer
        val root: View
        init {
            Instrumentation().setInTouchMode(touch)
            controller.create()
            activity = controller.get()
            (get(activity, "io") as ExecutorService).shutdownNow()
            field(activity, "io").set(activity, PendingExecutor())
            val library = get(activity, "library") as Library
            (get(library, "loader") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            val account = get(activity, "cloudAccount") as AccountController
            (get(account, "worker") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            field(activity, "detail").set(activity, Detail(Series("100", "触摸回归"), listOf("101", "102", "103")))
            field(activity, "foreground").set(activity, true)
            MainActivity::class.java.getDeclaredMethod("playEpisode", Int::class.javaPrimitiveType,
                Long::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(activity, 0, 0L, autoplay, false, false)
            // An unprepared ExoPlayer exposes real play intent without opening a media URI.
            player = ExoPlayer.Builder(activity).build().apply {
                setMediaItem(MediaItem.Builder().setMediaId("101").setUri("https://example.test/not-opened").build())
                playWhenReady = autoplay
            }
            field(activity, "player").set(activity, player)
            (get(activity, "playerView") as PlayerView).player = player
            root = get(activity, "root") as View
            // Do not start/resume: that would trigger the real startup updater and catalog traffic.
            controller.visible()
            layout()
        }
        val hud get() = get(activity, "hud") as View
        val controls get() = get(activity, "controls") as View
        fun layout() {
            val metrics = activity.resources.displayMetrics
            this@MobilePlaybackControlsTest.layout(activity.window.decorView, metrics.widthPixels, metrics.heightPixels)
        }
        fun resize(width: Int, height: Int) {
            val axis = if (width < height) "port" else "land"
            RuntimeEnvironment.setQualifiers("w${width}dp-h${height}dp-$axis-mdpi")
            val config = Configuration(activity.resources.configuration).apply {
                screenWidthDp = width
                screenHeightDp = height
                orientation = if (width < height) Configuration.ORIENTATION_PORTRAIT else Configuration.ORIENTATION_LANDSCAPE
            }
            activity.onConfigurationChanged(config)
            ShadowLooper.idleMainLooper()
            // Deliver the new measured bounds after the simulated system's pending traversals.
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
        }
        fun surfaceTap() { tapAt(root, root.width / 2f, 8f); layout() }
        fun button(label: String) = views(controls).filterIsInstance<TextView>().single { it.text.toString() == label }
        fun key(code: Int) {
            activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
            layout()
        }
        override fun close() {
            field(activity, "foreground").set(activity, false)
            controller.destroy()
            ShadowLooper.idleMainLooper()
        }
    }

    private fun layout(root: View, width: Int, height: Int) {
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, width, height)
        ShadowLooper.idleMainLooper()
    }

    private fun motion(root: View, action: Int, down: Long, at: Long, x: Float, y: Float) {
        val event = MotionEvent.obtain(down, at, action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
        try { root.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    private fun tapAt(root: View, x: Float, y: Float) {
        assertTrue("Regression must exercise Android touch mode, not focused remote clicks", root.isInTouchMode)
        val now = SystemClock.uptimeMillis()
        motion(root, MotionEvent.ACTION_DOWN, now, now, x, y)
        motion(root, MotionEvent.ACTION_UP, now, now + 40, x, y)
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
    }

    private fun tap(root: View, target: View) {
        val visible = Rect()
        assertTrue("Touch target must be visible: ${(target as? TextView)?.text}", target.getGlobalVisibleRect(visible))
        assertTrue("Touch target must have an area", visible.width() > 0 && visible.height() > 0)
        val origin = IntArray(2).also(root::getLocationOnScreen)
        tapAt(root, visible.exactCenterX() - origin[0], visible.exactCenterY() - origin[1])
    }

    @Test fun keyboardRemoteWithSeparatePressAndReleaseTimesExitsOnce() {
        PlaybackScreen(touch = false).use { screen ->
            screen.key(KeyEvent.KEYCODE_DPAD_UP)
            fun send(action: Int, time: Long, flags: Int = KeyEvent.FLAG_FROM_SYSTEM, device: Int = 12) {
                screen.activity.dispatchKeyEvent(KeyEvent(time, time, action, KeyEvent.KEYCODE_BACK,
                    0, 0, device, 158, flags, InputDevice.SOURCE_KEYBOARD))
            }
            send(KeyEvent.ACTION_DOWN, 500)
            send(KeyEvent.ACTION_UP, 520, device = 13)
            send(KeyEvent.ACTION_UP, 540, flags = 0)
            send(KeyEvent.ACTION_UP, 2600)
            assertTrue(get(screen.activity, "panel") as Boolean)
            send(KeyEvent.ACTION_DOWN, 3000)
            send(KeyEvent.ACTION_UP, 3080)
            assertFalse(get(screen.activity, "panel") as Boolean)
            send(KeyEvent.ACTION_UP, 3100)
            assertEquals("player", get(screen.activity, "screen"))
        }
    }

    @Test fun missingSoftwareDecoderOffersTheDecoderChooserInsteadOfLosingTheEpisode() {
        PlaybackScreen(autoplay = false).use { screen ->
            val prefs = screen.activity.getSharedPreferences("native-decoder-choice-v1", 0)
            prefs.edit().putString("mode", "SOFTWARE").commit()
            try {
                val failure = androidx.media3.exoplayer.ExoPlaybackException.createForRenderer(
                    IllegalStateException(), "fixture", 0,
                    androidx.media3.common.Format.Builder().setSampleMimeType("video/hevc").build(),
                    androidx.media3.common.C.FORMAT_UNSUPPORTED_SUBTYPE, false,
                    androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED)
                MainActivity::class.java.getDeclaredMethod("playerFailure", Throwable::class.java)
                    .apply { isAccessible = true }.invoke(screen.activity, failure)
                val label = get(screen.activity, "playbackText") as TextView
                assertTrue(label.text.toString(), label.text.contains("软件解码"))
                assertTrue(screen.button("切换解码").performClick())
                assertTrue(ShadowDialog.getLatestDialog().isShowing)
                assertEquals(0, get(screen.activity, "episodeIndex"))
            } finally { prefs.edit().remove("mode").commit() }
        }
    }

    @Test fun episodePickerOffersOnlyPlayableSeasonsAndDoesNotSwitchMerelyOnFocus() {
        PlaybackScreen(touch = false).use { screen ->
            val season = Series("100", "云海第二季")
            field(screen.activity, "detail").set(screen.activity, Detail(season, listOf("101","102","103")))
            field(screen.activity, "catalog").set(screen.activity, listOf(
                Series("400","云海之上第三季"), season, Series("300","云海第三季",badge = "待上线"),
                Series("200","云海第一季"), Series("200","云海第一季")))
            screen.key(KeyEvent.KEYCODE_DPAD_DOWN)
            val dialog = ShadowDialog.getLatestDialog()
            val decor = dialog.window!!.decorView
            layout(decor, 480, 324)
            val chips = views(decor).filterIsInstance<TextView>().filter { it.text.matches(Regex("第[0-9]+季")) }
            assertEquals(listOf("第1季", "第2季"), chips.map { it.text.toString() })
            assertTrue(chips.last().isSelected)
            assertTrue(chips.first().requestFocus())
            assertEquals("100", (get(screen.activity, "detail") as Detail).series.id)
            dialog.dismiss()
            ShadowLooper.idleMainLooper()
            assertEquals("101", screen.player.currentMediaItem!!.mediaId)
            assertTrue(screen.player.playWhenReady)
        }
    }

    private fun PlaybackScreen.seasonFixture(fail: () -> Boolean = { false }): PendingExecutor {
        val season = Series("100", "云海第二季")
        field(activity, "detail").set(activity, Detail(season, listOf("101","102","103")))
        field(activity, "catalog").set(activity, listOf(season, Series("200","云海第一季")))
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val result = when (request.url.encodedPath) {
                "/detail" -> "<html/>"
                "/reading/bookapi/directory/all_items/v/" -> {
                    assertEquals("200", request.url.queryParameter("book_id"))
                    if (fail()) throw java.io.IOException("offline")
                    """{"code":0,"data":{"item_data_list":[{"item_id":"201"},{"item_id":"202"}]}}"""
                }
                else -> throw java.io.IOException("no external requests")
            }
            Response.Builder().protocol(Protocol.HTTP_1_1).request(request).code(200)
                .message("fixture").body(result.toResponseBody()).build()
        }.build()
        field(activity, "repository").set(activity, com.hongguotv.core.ContentRepository(http))
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        return get(activity, "io") as PendingExecutor
    }

    @Test fun previewingASeasonOnlyChangesTheGridUntilAnEpisodeIsChosen() {
        PlaybackScreen().use { screen ->
            screen.player.seekTo(12_000)
            field(screen.activity, "playbackReady").set(screen.activity, true)
            val worker = screen.seasonFixture()
            val picker = ShadowDialog.getLatestDialog()
            val decor = picker.window!!.decorView
            fun labels() = views(decor).filterIsInstance<TextView>()
            assertTrue(labels().single { it.text == "第1季" }.performClick())
            worker.runLatest()
            ShadowLooper.idleMainLooper()
            layout(decor, 360, 600)
            assertTrue(picker.isShowing)
            assertTrue(labels().single { it.text == "第1季" }.isSelected)
            assertEquals("100", (get(screen.activity, "detail") as Detail).series.id)
            assertSame(screen.player, get(screen.activity, "player"))
            assertEquals(2, labels().count { it.contentDescription?.startsWith("第 ") == true })
            assertTrue(labels().single { it.contentDescription == "第 2 集" }.performClick())
            ShadowLooper.idleMainLooper()
            assertFalse(picker.isShowing)
            assertEquals("200", (get(screen.activity, "detail") as Detail).series.id)
            assertEquals(1, get(screen.activity, "episodeIndex"))
            val library = get(screen.activity, "library") as Library
            assertEquals("101", library.progress("100")?.episodeId)
            assertEquals(12_000L, library.progress("100")?.position)
            assertNull(library.progress("200"))
        }
    }

    @Test fun seasonFailureDoesNotReplaceTheGridAndLateSuccessCannotChangeAClosedPanel() {
        PlaybackScreen(autoplay = false).use { screen ->
            var offline = true
            val worker = screen.seasonFixture { offline }
            val dialog = ShadowDialog.getLatestDialog()
            fun first() = views(dialog.window!!.decorView).filterIsInstance<TextView>().single { it.text == "第1季" }
            first().performClick()
            worker.runLatest()
            ShadowLooper.idleMainLooper()
            assertTrue(views(dialog.window!!.decorView).any { it.contentDescription == "第 3 集" })
            offline = false
            first().performClick()
            worker.runLatest()
            dialog.dismiss()
            ShadowLooper.idleMainLooper()
            assertEquals("100", (get(screen.activity, "detail") as Detail).series.id)
            assertSame(screen.player, get(screen.activity, "player"))
            assertFalse(screen.player.playWhenReady)
        }
    }

    @Test fun firstSearchIsVisibleBeforeExpansionAndItsLateSeasonsCannotReplaceANewQuery() {
        PlaybackScreen().use { screen ->
            val activity = screen.activity
            val worker = get(activity, "io") as PendingExecutor
            val requests = mutableListOf<String>()
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val url = chain.request().url
                val term = url.queryParameter("query") ?: "补季"
                requests += term
                val body = when (term) {
                    "云海" -> """{"searchList":[{"series_id":"7","series_title":"云海第七季"}],"hasMore":false}"""
                    "山河" -> """{"searchList":[{"series_id":"8","series_title":"山河"}],"hasMore":false}"""
                    else -> """{"code":0,"data":[{"show_type":547,"video_data":[
                        {"series_id":"1","title":"云海第一季","episode_cnt":6,"content_type":1004}]}]}"""
                }
                Response.Builder().protocol(Protocol.HTTP_1_1).request(chain.request()).code(200)
                    .message("fixture").body(body.toResponseBody()).build()
            }.build()
            field(activity, "repository").set(activity, com.hongguotv.core.ContentRepository(http))
            fun search(q: String) {
                MainActivity::class.java.getDeclaredMethod("runSearch", String::class.java)
                    .apply { isAccessible = true }.invoke(activity, q)
            }
            fun ids() = (get(activity, "catalog") as List<*>).filterIsInstance<Series>().map { it.id }
            search("云海")
            worker.runLatest()
            ShadowLooper.idleMainLooper()
            assertEquals(listOf("云海"), requests)
            assertEquals(listOf("7"), ids())
            worker.runLatest()
            search("山河")
            worker.runLatest()
            ShadowLooper.idleMainLooper()
            assertEquals(listOf("8"), ids())
            search("云海")
            worker.runLatest()
            ShadowLooper.idleMainLooper()
            if (ids().size == 1) {
                worker.runLatest()
                ShadowLooper.idleMainLooper()
            }
            assertEquals(listOf("1", "7"), ids())
            assertEquals(listOf("云海", "补季", "山河"), requests)
        }
    }

    @Test fun bothPlaybackActivitiesFollowTheUsersRotationSettingWithoutRecreation() {
        val app = RuntimeEnvironment.getApplication()
        for (type in listOf(MainActivity::class.java, SourcePlaybackActivity::class.java)) {
            val info = app.packageManager.getActivityInfo(ComponentName(app, type), 0)
            assertTrue(type.simpleName, info.screenOrientation in listOf(
                ActivityInfo.SCREEN_ORIENTATION_FULL_USER, ActivityInfo.SCREEN_ORIENTATION_USER,
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED))
            val handled = ActivityInfo.CONFIG_ORIENTATION or ActivityInfo.CONFIG_SCREEN_SIZE or
                ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE or ActivityInfo.CONFIG_SCREEN_LAYOUT
            assertEquals(type.simpleName, handled, info.configChanges and handled)
        }
    }

    @Test fun rotatingWhilePlayingKeepsTheMediaQueueSurfacePositionAndOpenControls() {
        PlaybackScreen().use { screen ->
            screen.player.addMediaItem(MediaItem.Builder().setMediaId("102").setUri("https://example.test/next").build())
            screen.player.seekTo(12345L)
            screen.surfaceTap()
            val view = get(screen.activity, "playerView") as PlayerView
            val frame = views(view).filterIsInstance<AspectRatioFrameLayout>().single()
            frame.setAspectRatio(9f / 16f)
            val ticket = get(screen.activity, "generation")
            val firstPadding = screen.hud.paddingLeft
            screen.resize(360, 640)
            assertEquals("Rotation must not restart resolution or preloading", ticket, get(screen.activity, "generation"))
            assertSame(screen.player, view.player)
            assertEquals(2, screen.player.mediaItemCount)
            assertEquals("102", screen.player.getMediaItemAt(1).mediaId)
            assertEquals(12345L, screen.player.currentPosition)
            assertTrue(screen.player.playWhenReady)
            assertEquals("The portrait video must use the available width", view.width, frame.width)
            assertEquals(frame.width * 16f / 9f, frame.height.toFloat(), 1f)
            assertEquals(View.VISIBLE, screen.controls.visibility)
            assertTrue(screen.hud.paddingLeft < firstPadding)
            assertTrue(screen.button("选集").isShown)
            assertTrue(views(screen.controls).filterIsInstance<TextView>().any { it.text.startsWith("倍速") && it.isShown })
            screen.resize(640, 360)
            assertEquals("Portrait video must fit the shorter screen on return", view.height, frame.height)
            assertEquals(frame.height * 9f / 16f, frame.width.toFloat(), 1f)
            assertSame(view, get(screen.activity, "playerView"))
            assertEquals(ticket, get(screen.activity, "generation"))
            assertEquals(firstPadding, screen.hud.paddingLeft)
        }
    }

    @Test fun openEpisodePickerFitsAfterRotationAndClosingItDoesNotResumePausedVideo() {
        PlaybackScreen(autoplay = false).use { screen ->
            screen.surfaceTap()
            tap(screen.root, screen.button("选集"))
            val picker = ShadowDialog.getLatestDialog()
            screen.resize(320, 720)
            assertTrue("Open picker was discarded", picker.isShowing)
            val params = picker.window!!.attributes
            assertTrue("Picker must fit the new width", params.width in 1..320 && params.x + params.width <= 320)
            assertTrue("Picker should use the new height", params.height in 361..720)
            screen.resize(720, 320)
            assertTrue(picker.isShowing)
            assertTrue(picker.window!!.attributes.height in 1..320)
            picker.dismiss()
            ShadowLooper.idleMainLooper()
            assertFalse(screen.player.playWhenReady)
            assertSame(screen.player, get(screen.activity, "player"))
        }
    }

    @Test @Config(qualifiers = "w360dp-h760dp-port-mdpi")
    fun returningFromPortraitPlaybackKeepsEpisodeNumbersReadableAndRowsNavigable() {
        PlaybackScreen().use { screen ->
            field(screen.activity, "detail").set(screen.activity, Detail(
                Series("100", "竖屏选集"), (101..140).map(Int::toString)))
            screen.key(KeyEvent.KEYCODE_BACK)
            assertEquals("detail", get(screen.activity, "screen"))
            val numbers = views(screen.root).filter { it.contentDescription?.startsWith("第 ") == true }
                .filter { it.contentDescription.endsWith(" 集") }
            assertEquals(20, numbers.size)
            assertTrue("Narrow screens must not squeeze ten columns", numbers.all { it.width >= 44 })
            val nextRow = numbers.first { it.parent !== numbers.first().parent }
            assertEquals(nextRow.id, numbers.first().nextFocusDownId)
            assertEquals(numbers.first().id, nextRow.nextFocusUpId)
        }
    }

    @Test @Config(qualifiers = "w960dp-h540dp-land-television-mdpi")
    fun televisionKeepsItsLandscapePresentationAndRemoteControls() {
        PlaybackScreen(touch = false).use { screen ->
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, screen.activity.requestedOrientation)
            screen.key(KeyEvent.KEYCODE_DPAD_UP)
            assertTrue(screen.button("选集").isFocusable)
        }
    }

    private fun press(root: View): Long {
        val now = SystemClock.uptimeMillis()
        motion(root, MotionEvent.ACTION_DOWN, now, now, root.width / 2f, root.height / 4f)
        return now
    }

    private fun release(root: View, down: Long, action: Int = MotionEvent.ACTION_UP) {
        motion(root, action, down, SystemClock.uptimeMillis(), root.width / 2f, root.height / 4f)
        ShadowLooper.idleMainLooper()
    }

    private fun waitForLongPress() {
        ShadowLooper.idleMainLooper(ViewConfiguration.getLongPressTimeout().toLong() + 100, TimeUnit.MILLISECONDS)
    }

    @Test fun holdingTheSurfaceUsesExactlyDoubleSpeedThenRestoresCustomSpeedWithoutATap() {
        PlaybackScreen().use { screen ->
            val original = PlaybackParameters(1.25f, .95f)
            screen.player.playbackParameters = original
            val library = get(screen.activity, "library") as Library
            val saved = library.playbackSpeed
            val down = press(screen.root)
            assertEquals(original, screen.player.playbackParameters)
            waitForLongPress()
            assertEquals(2f, screen.player.playbackParameters.speed, 0f)
            assertEquals(original.pitch, screen.player.playbackParameters.pitch, 0f)
            assertEquals(saved, library.playbackSpeed, 0f)
            release(screen.root, down)
            assertEquals(original, screen.player.playbackParameters)
            assertFalse(get(screen.activity, "panel") as Boolean)
            assertTrue(screen.player.playWhenReady)
            screen.surfaceTap()
            assertTrue(get(screen.activity, "panel") as Boolean)
        }
    }

    @Test fun cancellationMotionAndLosingFocusCannotLeaveThePlayerAtDoubleSpeed() {
        PlaybackScreen().use { screen ->
            val root = screen.root
            screen.player.setPlaybackSpeed(1.5f)
            val canceled = press(root)
            waitForLongPress()
            assertEquals(2f, screen.player.playbackParameters.speed, 0f)
            release(root, canceled, MotionEvent.ACTION_CANCEL)
            assertEquals(1.5f, screen.player.playbackParameters.speed, 0f)
            val moved = press(root)
            motion(root, MotionEvent.ACTION_MOVE, moved, moved + 10, 16f, root.height / 4f)
            waitForLongPress()
            assertEquals(1.5f, screen.player.playbackParameters.speed, 0f)
            release(root, moved)
            assertFalse(get(screen.activity, "panel") as Boolean)
            val interrupted = press(root)
            waitForLongPress()
            assertEquals(2f, screen.player.playbackParameters.speed, 0f)
            screen.activity.onWindowFocusChanged(false)
            assertEquals(1.5f, screen.player.playbackParameters.speed, 0f)
            release(root, interrupted)
            assertFalse(get(screen.activity, "panel") as Boolean)
        }
    }

    @Test fun systemCancellationWithoutAnInputSourceClearsPendingAndActiveHolds() {
        PlaybackScreen().use { screen ->
            screen.player.setPlaybackSpeed(1.25f)
            fun cancel(down: Long) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
                try { screen.root.dispatchTouchEvent(event) } finally { event.recycle() }
                ShadowLooper.idleMainLooper()
            }
            cancel(press(screen.root))
            waitForLongPress()
            assertEquals(1.25f, screen.player.playbackParameters.speed, 0f)
            val down = press(screen.root)
            waitForLongPress()
            assertEquals(2f, screen.player.playbackParameters.speed, 0f)
            cancel(down)
            assertEquals(1.25f, screen.player.playbackParameters.speed, 0f)
            assertFalse(get(screen.activity, "panel") as Boolean)
        }
    }

    @Test fun leavingTheTouchSlopDuringAHoldRestoresSpeedWithoutOpeningControls() {
        PlaybackScreen().use { screen ->
            val root = screen.root
            val down = press(root)
            waitForLongPress()
            motion(root, MotionEvent.ACTION_MOVE, down, SystemClock.uptimeMillis(), root.width / 2f + 1, root.height / 4f)
            assertEquals(2f, screen.player.playbackParameters.speed, 0f)
            motion(root, MotionEvent.ACTION_MOVE, down, SystemClock.uptimeMillis(), 16f, root.height / 4f)
            assertEquals(1f, screen.player.playbackParameters.speed, 0f)
            release(root, down)
            assertFalse(get(screen.activity, "panel") as Boolean)
        }
    }

    @Test fun changingEpisodeOrRotatingDuringAHoldEndsItWithoutOverwritingTheNextSpeed() {
        PlaybackScreen().use { screen ->
            screen.player.setPlaybackSpeed(.75f)
            val down = press(screen.root)
            waitForLongPress()
            assertEquals(2f, screen.player.playbackParameters.speed, 0f)
            screen.player.setMediaItem(MediaItem.Builder().setMediaId("102").setUri("https://example.test/102").build())
            ShadowLooper.idleMainLooper()
            assertEquals(.75f, screen.player.playbackParameters.speed, 0f)
            screen.player.setPlaybackSpeed(1.5f)
            release(screen.root, down)
            assertEquals(1.5f, screen.player.playbackParameters.speed, 0f)
            val turning = press(screen.root)
            waitForLongPress()
            assertEquals(2f, screen.player.playbackParameters.speed, 0f)
            screen.resize(360, 640)
            assertEquals(1.5f, screen.player.playbackParameters.speed, 0f)
            release(screen.root, turning)
            assertFalse(get(screen.activity, "panel") as Boolean)
        }
    }

    @Test fun holdingPausedVideoDoesNotStartItOrChangeTheSelectedSpeed() {
        PlaybackScreen(autoplay = false).use { screen ->
            screen.player.setPlaybackSpeed(1.25f)
            val down = press(screen.root)
            waitForLongPress()
            assertEquals(1.25f, screen.player.playbackParameters.speed, 0f)
            assertFalse(screen.player.playWhenReady)
            release(screen.root, down)
            assertFalse(screen.player.playWhenReady)
            assertFalse(get(screen.activity, "panel") as Boolean)
        }
    }

    @Test fun explicitSourcePlaybackAlsoRestoresItsSpeedWhenTheFingerLifts() {
        Instrumentation().setInTouchMode(true)
        val app = RuntimeEnvironment.getApplication()
        val launch = Intent(app, SourcePlaybackActivity::class.java)
            .putExtra("url", "https://example.test/not-opened.mp4")
        val controller = Robolectric.buildActivity(SourcePlaybackActivity::class.java, launch).create()
        val activity = controller.get()
        try {
            val surface = get(activity, "view") as PlayerView
            val player = ExoPlayer.Builder(activity).build().apply {
                setMediaItem(MediaItem.fromUri("https://example.test/not-opened.mp4"))
                setPlaybackSpeed(1.25f)
                playWhenReady = true
            }
            field(activity, "foreground").set(activity, true)
            field(activity, "player").set(activity, player)
            surface.player = player
            surface.hideController()
            controller.visible()
            layout(activity.window.decorView, 640, 360)
            val down = press(surface)
            waitForLongPress()
            assertEquals(2f, player.playbackParameters.speed, 0f)
            release(surface, down)
            assertEquals(1.25f, player.playbackParameters.speed, 0f)
            assertTrue(player.playWhenReady)
        } finally {
            controller.destroy()
            ShadowLooper.idleMainLooper()
        }
    }

    @Test fun pausingDuringHoldRestoresSpeedAndDoesNotResumeOnRelease() {
        PlaybackScreen().use { screen ->
            screen.player.setPlaybackSpeed(1.25f)
            val down = press(screen.root)
            waitForLongPress()
            assertEquals(2f, screen.player.playbackParameters.speed, 0f)
            screen.player.pause()
            ShadowLooper.idleMainLooper()
            assertEquals(1.25f, screen.player.playbackParameters.speed, 0f)
            release(screen.root, down)
            assertFalse(screen.player.playWhenReady)
            assertFalse(get(screen.activity, "panel") as Boolean)
        }
    }

    @Test fun aSingleSurfaceTapOpensAndClosesControlsWithoutChangingPlayback() {
        PlaybackScreen().use { screen ->
            assertEquals(View.GONE, screen.hud.visibility)
            assertFalse((get(screen.activity, "playerView") as PlayerView).useController)
            screen.surfaceTap()
            assertEquals(View.VISIBLE, screen.hud.visibility)
            assertEquals(View.VISIBLE, screen.controls.visibility)
            assertTrue(get(screen.activity, "panel") as Boolean)
            screen.surfaceTap()
            assertEquals(View.GONE, screen.hud.visibility)
            assertFalse(get(screen.activity, "panel") as Boolean)
            assertSame(screen.player, get(screen.activity, "player"))
            assertEquals("101", screen.player.currentMediaItem?.mediaId)
            assertTrue(screen.player.playWhenReady)
            assertTrue(get(screen.activity, "requestedAutoplay") as Boolean)
        }
    }

    @Test fun firstTouchOpensEpisodePickerAndClosingItKeepsPausedIntent() {
        PlaybackScreen(autoplay = false).use { screen ->
            screen.surfaceTap()
            val episodes = screen.button("选集")
            assertFalse("An unfocused button must activate on its first touch", episodes.isFocused)
            tap(screen.root, episodes)
            assertNotNull(get(screen.activity, "episodePanel"))
            val dialog = ShadowDialog.getLatestDialog()
            assertTrue(dialog.isShowing)
            val decor = dialog.window!!.decorView
            layout(decor, 500, 320)
            tap(decor, views(decor).filterIsInstance<TextView>().single { it.text.toString() == "关闭" })
            assertNull(get(screen.activity, "episodePanel"))
            assertFalse(screen.player.playWhenReady)
            assertFalse(get(screen.activity, "requestedAutoplay") as Boolean)
            assertEquals(0, get(screen.activity, "episodeIndex"))
        }
    }

    @Test fun firstTouchOnAnUnfocusedEpisodeNumberSelectsIt() {
        Instrumentation().setInTouchMode(true)
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        var selected: Int? = null
        val panel = EpisodePanel(controller.get(), 24, 0, { _, _, _ -> }, { selected = it }, {})
        try {
            panel.show()
            val decor = ShadowDialog.getLatestDialog().window!!.decorView
            layout(decor, 500, 320)
            val second = views(decor).single { it.contentDescription == "第 2 集" }
            assertFalse(second.isFocused)
            tap(decor, second)
            assertEquals(1, selected)
        } finally { panel.dismiss(); controller.pause().stop().destroy() }
    }

    @Test fun remoteUpDownAndBackKeepTheirOriginalActionsAfterTouchSupport() {
        PlaybackScreen(touch = false).use { screen ->
            screen.key(KeyEvent.KEYCODE_DPAD_UP)
            assertEquals(View.VISIBLE, screen.controls.visibility)
            assertTrue(screen.button("选集").isFocusable)
            screen.key(KeyEvent.KEYCODE_BACK)
            assertEquals(View.GONE, screen.hud.visibility)
            assertEquals("player", get(screen.activity, "screen"))
            screen.key(KeyEvent.KEYCODE_DPAD_DOWN)
            assertNotNull(get(screen.activity, "episodePanel"))
            assertFalse(screen.player.playWhenReady)
            val dialog = ShadowDialog.getLatestDialog()
            dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
            dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
            ShadowLooper.idleMainLooper()
            assertNull(get(screen.activity, "episodePanel"))
            assertTrue(screen.player.playWhenReady)
            assertEquals(0, get(screen.activity, "episodeIndex"))
            assertEquals("player", get(screen.activity, "screen"))
        }
    }

    @Test fun unpairedOrCanceledBackReleaseNeverClosesPlaybackControls() {
        PlaybackScreen(touch = false).use { screen ->
            screen.key(KeyEvent.KEYCODE_DPAD_UP)
            screen.activity.dispatchKeyEvent(KeyEvent(10, 20, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0))
            assertTrue(get(screen.activity, "panel") as Boolean)
            screen.activity.dispatchKeyEvent(KeyEvent(30, 30, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0))
            screen.activity.dispatchKeyEvent(KeyEvent(30, 40, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0,
                0, 0, 0, KeyEvent.FLAG_CANCELED))
            assertTrue(get(screen.activity, "panel") as Boolean)
        }
    }

    @Test fun hdmiReleaseWithIndependentTimestampClosesControlsOnlyOnce() {
        PlaybackScreen(touch = false).use { screen ->
            screen.key(KeyEvent.KEYCODE_DPAD_UP)
            fun cec(down: Long, at: Long, action: Int) = KeyEvent(down, at, action,
                KeyEvent.KEYCODE_BACK, 0, 0, 7, 0, 0, InputDevice.SOURCE_HDMI)
            screen.activity.dispatchKeyEvent(cec(100, 100, KeyEvent.ACTION_DOWN))
            screen.activity.dispatchKeyEvent(cec(150, 150, KeyEvent.ACTION_UP))
            assertFalse(get(screen.activity, "panel") as Boolean)
            assertEquals("player", get(screen.activity, "screen"))
            screen.activity.dispatchKeyEvent(cec(150, 150, KeyEvent.ACTION_UP))
            assertEquals("player", get(screen.activity, "screen"))
        }
    }

}
