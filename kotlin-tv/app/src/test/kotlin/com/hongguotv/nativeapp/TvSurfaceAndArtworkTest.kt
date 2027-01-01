// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaFormat
import android.view.TextureView
import android.widget.ImageView
import androidx.media3.ui.PlayerView
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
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
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowMediaCodecList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class TvSurfaceAndArtworkTest {
    @Test fun mstarVideoDecoderUsesATextureWithoutStartingPlayback() {
        val capabilities = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(MediaFormat.createVideoFormat("video/hevc", 1920, 1080))
            .setColorFormats(intArrayOf(19)).build()
        val info = MediaCodecInfoBuilder.newBuilder().setName("OMX.MS.HEVC.Decoder")
            .setIsEncoder(false).setCapabilities(capabilities).build()
        ShadowMediaCodecList.reset()
        ShadowMediaCodecList.addCodec(info)
        try {
            val codecs = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
            assertTrue("Expected a registered MStar video codec", codecs.any {
                it.name == info.name && !it.isEncoder && "video/hevc" in it.supportedTypes
            })
            val intent = Intent(RuntimeEnvironment.getApplication(), SourcePlaybackActivity::class.java)
                .putExtra("url", "https://example.test/not-opened.mp4")
            val screen = Robolectric.buildActivity(SourcePlaybackActivity::class.java, intent).create()
            try {
                val view = SourcePlaybackActivity::class.java.getDeclaredField("view")
                    .apply { isAccessible = true }.get(screen.get()) as PlayerView
                assertTrue("MStar surface: ${view.videoSurfaceView?.javaClass?.simpleName}", view.videoSurfaceView is TextureView)
            } finally { screen.destroy() }
        } finally { ShadowMediaCodecList.reset() }
    }

    @Test fun noMatchingDecoderKeepsTheDefaultSurface() {
        ShadowMediaCodecList.reset()
        val view = PlaybackSurface.playerView(RuntimeEnvironment.getApplication())
        assertTrue(view.videoSurfaceView is android.view.SurfaceView)
    }

    @Test fun absentHeicCoverRetriesAsPublicJpegWithoutForwardingTheQuery() {
        val screen = Robolectric.buildActivity(Activity::class.java).setup()
        val poster = ImageView(screen.get())
        screen.get().setContentView(poster)
        val loader = ArtworkLoader(screen.get())
        try {
            val path = "/novel-pic/xyz~tplv-a:400:0"
            val heic = "https://p3-reading-sign.fqnovelpic.com$path.heic?x-signature=fixture"
            val jpeg = "https://p3-novel.byteimg.com$path.jpeg"
            val urls = CopyOnWriteArrayList<String>()
            val bytes = ByteArrayOutputStream().apply {
                Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 90, this)
            }.toByteArray()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val url = chain.request().url.toString()
                urls.add(url)
                Response.Builder().protocol(Protocol.HTTP_1_1).request(chain.request())
                    .code(if (url == jpeg) 200 else 404).message("fixture").body(bytes.toResponseBody()).build()
            }.build()
            ArtworkLoader::class.java.getDeclaredField("http").apply { isAccessible = true }.set(loader, client)
            loader.load(poster, heic, widthPx = 32, heightPx = 32)
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (poster.drawable == null && System.nanoTime() < end) {
                ShadowLooper.idleMainLooper()
                Thread.sleep(10)
            }
            assertEquals(listOf(heic, jpeg), urls)
            assertNotNull(poster.drawable)
        } finally {
            loader.close()
            screen.pause().stop().destroy()
        }
    }
}
