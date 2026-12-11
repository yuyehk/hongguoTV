// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import com.hongguotv.core.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FeedStartupCacheTest {
    private val page = CatalogPage(listOf(Series("101", "缓存作品")), true)

    @Test
    fun sourcesAreSeparateAndAccountChangeOrExpiryCannotReuseOldStarter() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        var now = 1000L
        val cache = FeedStartupCache(controller.get()) { now }
        try {
            cache.save("test-account-a", "recommend", page)
            assertNotNull(cache.load("test-account-a", "recommend"))
            assertNull(cache.load("test-account-a", DramaCategory.COMIC.route))
            now += 600001
            assertNull(cache.load("test-account-a", "recommend"))
            cache.save("test-account-a", "recommend", page)
            assertNull(cache.load("test-account-b", "recommend"))
            assertNull(cache.load("test-account-a", "recommend"))
            cache.save("test-account-a", "recommend", page)
            controller
                .get()
                .getSharedPreferences(
                    "native-feed-startup-v1",
                    android.content.Context.MODE_PRIVATE,
                )
                .edit()
                .putInt("recommend", 42)
                .apply()
            assertNull(cache.load("test-account-a", "recommend"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun verifiedFirstEpisodeSurvivesBackendRecreationWithoutFeedOrDetailRequest() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val cache = FeedStartupCache(controller.get()) { 1000L }
        cache.save("guest", "recommend", page)
        val paths = java.util.concurrent.CopyOnWriteArrayList<String>()
        val ranges = java.util.concurrent.CopyOnWriteArrayList<String>()
        val file = ByteArray(1024 * 1024)
        java.nio.ByteBuffer.wrap(file)
            .putInt(8)
            .put("ftyp".toByteArray())
            .putInt(8)
            .put("moov".toByteArray())
        fun transport() =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    // Registration is transport setup, not a feed/detail/media cache request.
                    if (req.url.encodedPath == "/service/2/device_register/") {
                        return@addInterceptor Response.Builder().request(req)
                            .protocol(Protocol.HTTP_1_1).message("test").code(200)
                            .body("""{"device_id":"1234567890123456789","install_id":"2234567890123456789"}""".toResponseBody())
                            .build()
                    }
                    paths += req.url.encodedPath
                    val builder =
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("test")
                    if (req.header("Range") != null) {
                        val header = req.header("Range")!!
                        ranges += header
                        val limits = header.removePrefix("bytes=").split('-').map(String::toInt)
                        builder
                            .code(206)
                            .header("Content-Range", "bytes ${limits[0]}-${limits[1]}/${file.size}")
                            .body(file.copyOfRange(limits[0], limits[1] + 1).toResponseBody())
                            .build()
                    } else {
                        val json =
                            when (req.url.encodedPath) {
                                "/detail" ->
                                    """<script>_ROUTER_DATA={"loaderData":{"detail_page":{"seriesDetail":{"series_id":"101","series_title":"缓存作品","vid_list":["10101","10102"]}}}};</script>"""
                                "/novel/player/video_model/v1/" -> {
                                    assertEquals("POST", req.method)
                                    assertEquals("reading.snssdk.com", req.url.host)
                                    for (header in listOf("Cookie", "Cookie2"))
                                        assertNull(req.header(header))
                                    assertEquals("74732", req.url.queryParameter("version_code"))
                                    assertEquals("7.4.7.32", req.url.queryParameter("version_name"))
                                    assertEquals("gzip", req.header("Content-Encoding"))
                                    val buffer = okio.Buffer()
                                    checkNotNull(req.body).writeTo(buffer)
                                    val bytes = buffer.readByteArray()
                                    val stub = java.security.MessageDigest.getInstance("MD5").digest(bytes)
                                        .joinToString("") { "%02X".format(it.toInt() and 255) }
                                    assertEquals(stub, req.header("x-ss-stub"))
                                    val payload = org.json.JSONObject(java.util.zip.GZIPInputStream(bytes.inputStream()).reader().use { it.readText() })
                                    assertEquals("10101", payload.getString("video_id"))
                                    assertEquals(4, payload.getInt("device_level"))
                                    assertEquals(1024, payload.getInt("video_platform"))
                                    assertEquals(0, payload.getInt("video_id_type"))
                                    assertTrue(payload.getBoolean("need_all_video_definition"))
                                    assertFalse(payload.getBoolean("need_mp4_align"))
                                    assertFalse(payload.getBoolean("use_os_player"))
                                    """{"data":{"10101":{"video_model":{"video_list":[{"main_url":"https://example.test/video","video_meta":{"definition":"720p","codec_type":"h264","vwidth":720,"vheight":1280},"encrypt_info":{"encrypt":false}}]}}}}"""
                                }
                                else -> error("Unexpected request")
                            }
                        builder.code(200).body(json.toResponseBody()).build()
                    }
                }
                .build()
        try {
            repeat(2) {
                val backend = PublicFeedBackend(720, http = transport(), startupCache = cache)
                try {
                    val result = backend.recommendations(1, DramaFeedState().recommendationCursor)
                    backend.trial(result.items.single()).use { clip ->
                        assertEquals("10101", clip.episodeId)
                        assertEquals(2, clip.episodeCount)
                        assertEquals(32 * 1024, clip.video.cachedBytes(0))
                    }
                } finally {
                    backend.close()
                }
            }
            assertEquals(1, paths.count { it == "/detail" })
            assertEquals(2, paths.count { it == "/novel/player/video_model/v1/" })
            assertEquals(listOf("bytes=0-262143", "bytes=0-262143"), ranges)
            assertEquals(5, paths.size)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
