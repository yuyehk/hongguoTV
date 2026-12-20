// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import java.util.zip.GZIPInputStream
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Native protocol regression for N3 0.16.30/0.16.36; only the HTTP boundary is isolated. */
class UpstreamPlaybackProtocolTest {
    private val device = mapOf("iid" to "11", "device_id" to "22", "cdid" to "synthetic")
    private val unsigned = MobilePlaybackSigner { url, _, _ -> MobileSignedRequest(url, emptyMap()) }
    private val singlePath = "/novel/player/video_model/v1/"
    private val tabPath = "/reading/bookapi/video_tab/multi_video_model/v1/"
    private fun model(codec: String = "h264") = JSONObject().put("video_list", JSONObject().put("v",
        JSONObject().put("codec_type", codec).put("main_url", "https://example.test/episode-123.mp4")
            .put("vwidth", 1280).put("vheight", 720)))
    private fun single(value: Any = model(), id: String? = null) = JSONObject().put("code", 0)
        .put("data", JSONObject().put("video_model", value).apply { id?.let { put("video_id", it) } }).toString()
    private fun batch(value: JSONObject = model()) = JSONObject().put("code", 0)
        .put("data", JSONObject().put("123", JSONObject().put("video_model", value))).toString()
    private fun client(requests: MutableList<Request>, reply: (Request) -> Pair<Int, String>) =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request(); requests += request
            val (status, body) = reply(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status)
                .message("offline").body(body.toResponseBody()).build()
        }.build()

    @Test fun theCurrentSingleEpisodeRequestRecoversBothDocumentedResponseShapes() {
        for (asString in listOf(false, true)) {
            val requests = mutableListOf<Request>()
            val video = model()
            val http = client(requests) { request ->
                if (request.url.encodedPath == singlePath) 200 to single(if (asString) video.toString() else video)
                else 200 to "" // The obsolete batch path can still answer HTTP 200 with zero bytes.
            }
            val result = MobilePlayback.ladder("123", device, http, unsigned, 1800000000000L)
            assertEquals("https://example.test/episode-123.mp4", result.renditions.single().url)
            val request = requests.single()
            assertEquals("POST", request.method)
            assertEquals("reading.snssdk.com", request.url.host)
            assertEquals("74732", request.url.queryParameter("version_code"))
            assertEquals("7.4.7.32", request.url.queryParameter("version_name"))
            val bytes = Buffer().also { request.body!!.writeTo(it) }.readByteArray()
            assertEquals("gzip", request.header("Content-Encoding"))
            assertEquals(digest("MD5", bytes).hex().uppercase(), request.header("x-ss-stub"))
            val body = JSONObject(GZIPInputStream(bytes.inputStream()).reader().readText())
            assertEquals("123", body.getString("video_id"))
            assertEquals(0, body.getInt("video_id_type"))
            assertEquals(4, body.getInt("device_level"))
            assertEquals(1024, body.getInt("video_platform"))
            assertEquals(4, body.getInt("source"))
            assertFalse(body.has("mixed_video_id_map"))
            assertNull(request.header("Cookie")); assertNull(request.header("Cookie2"))
        }
    }

    @Test fun lfSingleCanRecoverAfterAllThreeBodylessRoutesAreEmpty() {
        val requests = mutableListOf<Request>()
        val http = client(requests) { request ->
            200 to if (request.url.host == "api5-normal-lf.fqnovel.com" && request.method == "POST") single() else ""
        }
        assertEquals(1, MobilePlayback.ladder("123", device, http, unsigned, 1000).renditions.size)
        assertEquals(listOf("reading.snssdk.com", "api5-normal-sinfonlineb.fqnovel.com",
            "api5-normal-hl.fqnovel.com", "api5-normal-lf.fqnovel.com", "api5-normal-lf.fqnovel.com"), requests.map { it.url.host })
        assertEquals(listOf("POST", "GET", "GET", "GET", "POST"), requests.map { it.method })
        assertEquals(listOf("22"), requests.map { it.url.queryParameter("device_id") }.distinct())
        requests.filter { it.method == "GET" }.forEach {
            assertEquals(tabPath, it.url.encodedPath); assertEquals("123", it.url.queryParameter("video_id"))
            assertNull(it.body); assertNull(it.header("Content-Encoding")); assertNull(it.header("x-ss-stub"))
        }
    }

    @Test fun aValidPrimaryWithoutAnyCodecCanRecoverFromTheTabModel() {
        val requests = mutableListOf<Request>()
        val http = client(requests) { request ->
            200 to if (request.method == "POST") single(JSONObject().put("video_list", JSONObject())) else batch()
        }
        assertEquals("h264", MobilePlayback.ladder("123", device, http, unsigned, 1000).renditions.single().codec)
        assertEquals(listOf(singlePath, tabPath), requests.map { it.url.encodedPath })
    }

    @Test fun emptyModelRoutesAreFiniteAndNeverAcceptAnUnrelatedBatchEpisode() {
        val requests = mutableListOf<Request>()
        val http = client(requests) { 200 to "" }
        assertThrows(EmptyPlaybackResponseException::class.java) { MobilePlayback.model("123", device, http, unsigned, 1000) }
        assertEquals(5, requests.size)
        for (body in listOf(single(model(), "999"), batch().replace("\"123\"", "\"999\""))) {
            requests.clear()
            val wrong = client(requests) { 200 to body }
            assertThrows(PlaybackSourceException::class.java) { MobilePlayback.model("123", device, wrong, unsigned, 1000) }
            assertEquals(1, requests.size)
        }
    }

    @Test fun denialMalformedDataAndCancellationStopTheRouteChain() {
        for (failure in listOf(403 to "", 429 to "", 200 to "{", 200 to "{\"code\":110001}")) {
            val requests = mutableListOf<Request>()
            val http = client(requests) { if (requests.size == 1) 200 to "" else failure }
            assertThrows(IOException::class.java) { MobilePlayback.model("123", device, http, unsigned, 1000) }
            assertEquals(2, requests.size)
        }
        val requests = mutableListOf<Request>(); val scope = RequestScope()
        val http = client(requests) { scope.cancel(); 200 to "" }
        assertThrows(IOException::class.java) { scope.run { MobilePlayback.model("123", device, http, unsigned, 1000) } }
        assertEquals(1, requests.size)
    }

    @Test fun speculativePlaybackNeverRegistersAnUninitializedSession() {
        val requests = mutableListOf<Request>()
        val http = client(requests) { request ->
            200 to if (request.url.encodedPath.contains("device_register")) "{\"device_id\":\"22\",\"install_id\":\"11\"}" else batch()
        }
        assertThrows(IOException::class.java) { PlaybackSession(http, { 1000 }, unsigned).model("123", false) }
        assertTrue(requests.isEmpty())
    }

    @Test fun speculativePlaybackUsesAnEstablishedIdentityButDoesNotExpandEmptyRoutes() {
        val requests = mutableListOf<Request>(); var empty = false
        val http = client(requests) { request ->
            200 to when {
                request.url.encodedPath.contains("device_register") -> "{\"device_id\":\"22\",\"install_id\":\"11\"}"
                empty -> ""
                else -> batch()
            }
        }
        val session = PlaybackSession(http, { 1000 }, unsigned)
        session.model("123"); requests.clear(); empty = true
        assertThrows(EmptyPlaybackResponseException::class.java) { session.model("123", false) }
        assertEquals(1, requests.size)
        assertEquals(singlePath, requests.single().url.encodedPath)
    }

    @Test fun currentV5EnvelopeMatchesTheIndependentUpstreamSyntheticWireVector() {
        val fixture = JSONObject(javaClass.getResource("/mobile-v5-current-envelope.json")!!.readText())
        val values = fixture.getJSONObject("identity"); val order = fixture.getJSONArray("queryOrder")
        val identity = (0 until order.length()).associate { order.getString(it).let { key -> key to values.getString(key) } }
        val signer = MobileV5Signer({ 1800000000000 }, identity, { 0.5 }, "synthetic")
        val actual = signer.signPlayback("https://example.test/model", identity, decode64(fixture.getString("body")), 1800000000000)
        assertEquals(fixture.getString("url"), actual.url)
        val headers = fixture.getJSONObject("headers")
        headers.keys().forEach { assertEquals(it, headers.getString(it), actual.headers[it]) }
    }

    @Test fun optionalVodFailureKeepsTheDirectCompatibleTabRendition() {
        val requests = mutableListOf<Request>()
        val tab = model().put("fallback_api", "https://vod.example.test/fplay?vid=123")
        val http = client(requests) { request ->
            if (request.url.encodedPath == tabPath) 200 to batch(tab) else 503 to ""
        }
        val result = MobilePlayback.decoderFallbackLadder("123", device, http, unsigned, 1000) { it.codec == "h264" }
        assertEquals("https://example.test/episode-123.mp4", result!!.renditions.single().url)
        assertEquals(2, requests.size) // No repeated codec/network probing after this optional failure.
    }

    @Test fun optionalVodDoesNotHideCancellationOrAnExplicitThreadInterruption() {
        for (cancel in listOf(false, true)) {
            val requests = mutableListOf<Request>(); val scope = RequestScope()
            val tab = model().put("fallback_api", "https://vod.example.test/fplay?vid=123")
            val http = client(requests) { request ->
                if (request.url.encodedPath == tabPath) 200 to batch(tab) else {
                    if (cancel) scope.cancel()
                    throw java.io.InterruptedIOException("interrupted")
                }
            }
            assertThrows(IOException::class.java) { scope.run {
                MobilePlayback.decoderFallbackLadder("123", device, http, unsigned, 1000) { true }
            } }
            assertEquals(2, requests.size)
        }
    }

    @Test fun optionalVodFailureKeepsDirectRowsWhoseMetadataCannotProveDecoderSupport() {
        val requests = mutableListOf<Request>()
        val tab = model().put("fallback_api", "https://vod.example.test/fplay?vid=123").apply {
            getJSONObject("video_list").getJSONObject("v").put("vwidth", 1920).put("vheight", 1080)
        }
        val http = client(requests) { request ->
            if (request.url.encodedPath == tabPath) 200 to batch(tab) else 503 to ""
        }
        // Metadata can overstate the coded dimensions; only the App's actual MP4 probe can reject it.
        val result = MobilePlayback.decoderFallbackLadder("123", device, http, unsigned, 1000) { false }
        assertEquals("https://example.test/episode-123.mp4", result!!.renditions.single().url)
        assertEquals(1080, result.renditions.single().quality)
        assertEquals(2, requests.size) // Do not repeat codec requests after the optional failure.
        assertEquals("1", requests.last().url.queryParameter("codec_type"))
    }

    @Test fun preferred1080UsesTheTabDirectlyAndPreloadsWithOneRequest() {
        val requests = mutableListOf<Request>()
        val high = model().apply { getJSONObject("video_list").getJSONObject("v")
            .put("main_url", "https://example.test/episode-123-1080.mp4").put("vwidth", 1920).put("vheight", 1080) }
        val http = client(requests) { request ->
            200 to when {
                request.url.encodedPath.contains("device_register") -> "{\"device_id\":\"22\",\"install_id\":\"11\"}"
                request.method == "GET" -> batch(high)
                else -> single()
            }
        }
        val repository = ContentRepository(http, { 1800000000000L })
        val ladder = repository.streamLadder("123", preferredQuality = 1080)
        assertEquals(1080, ladder.renditions.single().quality)
        assertTrue(ladder.qualityUpgrades.isEmpty())
        assertEquals("https://example.test/episode-123-1080.mp4", ladder.renditions.single().url)
        assertEquals(listOf(tabPath), requests.drop(1).map { it.url.encodedPath })
        assertEquals(1, requests.mapNotNull { it.url.queryParameter("device_id") }.distinct().size)
        requests.clear()
        val prefetch = repository.streamLadder("123", allowIdentityRecovery = false, preferredQuality = 1080)
        assertEquals(1080, prefetch.renditions.single().quality)
        assertTrue(prefetch.qualityUpgrades.isEmpty())
        assertEquals(1, requests.size)
    }

    @Test fun emptyTabIsNotProbedTwiceAndWrongEpisodeIsNeverUsed() {
        for (scenario in listOf("empty", "other", "denied", "allEmpty")) {
            val requests = mutableListOf<Request>()
            val http = client(requests) { request ->
                when {
                    scenario == "allEmpty" -> 200 to ""
                    request.method == "POST" -> 200 to single()
                    scenario == "denied" -> 403 to ""
                    scenario == "other" -> 200 to batch().replace("123", "999")
                    else -> 200 to ""
                }
            }
            fun resolve() = MobilePlayback.model("123", device, http, unsigned, 1000, preferTab = true)
            when (scenario) {
                "empty" -> {
                    assertEquals("h264", MobilePlayback.ladder(resolve()).renditions.single().codec)
                    assertEquals(listOf(tabPath, singlePath), requests.map { it.url.encodedPath })
                }
                "allEmpty" -> {
                    assertThrows(EmptyPlaybackResponseException::class.java) { resolve() }
                    assertEquals(5, requests.size)
                    assertEquals(5, requests.distinctBy { it.url.host to it.url.encodedPath }.size)
                }
                else -> {
                    assertThrows(PlaybackSourceException::class.java) { resolve() }
                    assertEquals(1, requests.size)
                }
            }
        }
    }

    @Test fun tabTimeoutUsesSingleButCancellationStopsImmediately() {
        for (cancel in listOf(false, true)) {
            val requests = mutableListOf<Request>(); val scope = RequestScope()
            val http = client(requests) { request ->
                when {
                    request.url.encodedPath.contains("device_register") -> 200 to "{\"device_id\":\"22\",\"install_id\":\"11\"}"
                    request.method == "GET" -> {
                        if (cancel) scope.cancel()
                        throw java.net.SocketTimeoutException("timeout")
                    }
                    else -> 200 to single()
                }
            }
            val repository = ContentRepository(http, { 1800000000000L })
            if (cancel) assertThrows(IOException::class.java) {
                scope.run { repository.streamLadder("123", preferredQuality = 1080) }
            } else {
                val ladder = scope.run { repository.streamLadder("123", preferredQuality = 1080) }
                assertEquals(720, ladder.renditions.single().quality)
                assertTrue(ladder.qualityUpgrades.isEmpty())
            }
            val expected = if (cancel) listOf(tabPath) else listOf(tabPath, singlePath)
            assertEquals(expected, requests.drop(1).map { it.url.encodedPath })
        }
    }
}
