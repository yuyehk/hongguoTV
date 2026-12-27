// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.ContentRepository
import com.hongguotv.core.RequestScope
import java.nio.ByteBuffer
import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaybackCodedSizeTest {
    @Test fun retryAvoidsTheFrozenUrlEvenWithFreshQueryAndKeepsQuality() {
        val rows = model(Triple("frozen", 1920, 1080), Triple("alternate", 1920, 1080),
            Triple("low", 1280, 720))
        val paths = mutableListOf<String>()
        val http = http(rows, rows, mapOf("/frozen" to (1920 to 1080),
            "/alternate" to (1920 to 1080)), paths)
        val opened = checkNotNull(openStream(http, ContentRepository(http), "101", 1080, { true },
            requireFullHd = true, stalledUrl = "https://cdn.example.test/frozen?time=old") { true })
        try {
            assertEquals(1080, opened.track?.height)
            assertEquals(listOf("/alternate"), paths.filter { it in setOf("/alternate", "/frozen", "/low") })
        } finally { opened.video.close() }
    }

    @Test fun mislabelledByteVc2TrackCannotEnterTheNativeQueue() {
        assertFalse(CodecCapabilities.supports(com.hongguotv.core.VideoTracks.Track("bvc2", 1920, 1080)))
        assertFalse(CodecCapabilities.supports("ByteVC2", 1920, 1080))
        assertTrue(CodecCapabilities.supports("unspecified", null, null))
    }

    @Test fun brokenFullHdRouteCanUseAnotherFullHdStreamWithoutOpening720() {
        val rows = model(Triple("first", 1920, 1080), Triple("second", 1920, 1080), Triple("low", 1280, 720))
        val paths = mutableListOf<String>()
        val http = http(rows, rows, mapOf("/second" to (1920 to 1080)), paths, failedMedia = setOf("/first"))
        val opened = checkNotNull(openStream(http, ContentRepository(http), "101", 1080,
            { true }, requireFullHd = true) { true })
        try {
            assertEquals(1080, opened.track?.height)
            assertTrue(opened.rendition?.url?.endsWith("/second") == true)
            assertTrue("/first" in paths)
            assertFalse("/low" in paths)
        } finally { opened.video.close() }
    }

    @Test fun badMetadataDoesNotUseUpTheSingleRetryAfterTransportFailure() {
        val rows = model(Triple("mislabelled", 1920, 1080), Triple("offline", 1920, 1080),
            Triple("healthy", 1920, 1080), Triple("low", 1280, 720))
        val paths = mutableListOf<String>()
        val http = http(rows, rows, mapOf("/mislabelled" to (1280 to 720), "/healthy" to (1920 to 1080)),
            paths, failedMedia = setOf("/offline"))
        val opened = checkNotNull(openStream(http, ContentRepository(http), "101", 1080,
            { true }, requireFullHd = true) { true })
        try {
            assertEquals(1080, opened.track?.height)
            assertEquals(listOf("/mislabelled", "/offline", "/healthy"), paths.takeLast(3))
        } finally { opened.video.close() }
    }

    @Test fun transportRetryIsBoundedAndExcludedFromBackgroundPreload() {
        for (foreground in listOf(true, false)) {
            val rows = model(Triple("first", 1920, 1080), Triple("second", 1920, 1080),
                Triple("third", 1920, 1080), Triple("low", 1280, 720))
            val paths = mutableListOf<String>()
            val failing = setOf("/first", "/second", "/third", "/low")
            val http = http(rows, rows, emptyMap(), paths, failedMedia = failing)
            val repository = ContentRepository(http)
            if (!foreground) repository.streamLadder("101", preferredQuality = 1080)
            assertThrows(IOException::class.java) {
                openStream(http, repository, "101", 1080, { true },
                    allowIdentityRecovery = foreground, requireFullHd = true) { true }
            }
            assertEquals(if (foreground) listOf("/first", "/second") else listOf("/first"),
                paths.filter { it in failing })
        }
    }

    private fun box(type: String, bytes: ByteArray = byteArrayOf()): ByteArray =
        ByteBuffer.allocate(8 + bytes.size).putInt(8 + bytes.size).put(type.toByteArray()).put(bytes).array()
    private fun video(width: Int, height: Int): ByteArray {
        val sample = ByteBuffer.allocate(40).apply { position(24); putShort(width.toShort()); putShort(height.toShort()) }.array()
        val stsd = box("stsd", ByteBuffer.allocate(8).putInt(0).putInt(1).array() + box("hvc1", sample))
        return box("ftyp") + box("moov", box("trak", box("mdia", box("minf", box("vmhd") + box("stbl", stsd)))))
    }
    private fun model(vararg rows: Triple<String, Int, Int>) = """{"video_list":[${rows.joinToString(",") {
        """{"main_url":"https://cdn.example.test/${it.first}","video_meta":{"codec_type":"h265","vwidth":${it.second},"vheight":${it.third}},"encrypt_info":{"encrypt":false}}"""
    }}]}"""
    private fun http(primary: String, fallback: String? = null, media: Map<String, Pair<Int, Int>>,
        paths: MutableList<String>, failedMedia: Set<String> = emptySet(),
        stalledMedia: Set<String> = emptySet(), onMedia: (String) -> Unit = {}): OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request(); val path = request.url.encodedPath
        paths += path
        val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture")
        val json = when {
            path == "/service/2/device_register/" -> """{"device_id":"22","install_id":"11"}"""
            path == "/novel/player/video_model/v1/" || path == "/novel/player/multi_video_model/preload/v1" ->
                """{"code":0,"data":{"101":{"video_model":$primary}}}"""
            path == "/reading/bookapi/video_tab/multi_video_model/v1/" ->
                """{"code":0,"data":{"101":{"video_model":${checkNotNull(fallback)}}}}"""
            else -> null
        }
        if (json != null) response.code(200).body(json.toResponseBody()).build() else {
            onMedia(path)
            if (path in failedMedia) return@addInterceptor response.code(503).body("".toResponseBody()).build()
            if (path in stalledMedia) {
                val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
                while (!chain.call().isCanceled() && System.nanoTime() < deadline) Thread.sleep(10)
                throw IOException("fixture stalled media")
            }
            val dimensions = checkNotNull(media[path]) { "Unexpected media path: $path" }
            val bytes = video(dimensions.first, dimensions.second)
            response.code(206).header("Content-Range", "bytes 0-${bytes.lastIndex}/${bytes.size}")
                .body(bytes.toResponseBody()).build()
        }
    }.build()

    @Test fun realCodedSizeAboveUserLimitIsSkippedEvenWhenMetadataClaims720p() {
        val paths = mutableListOf<String>()
        val http = http(model(Triple("high", 720, 1280), Triple("low", 480, 854)),
            media = mapOf("/high" to (1080 to 1920), "/low" to (480 to 854)), paths = paths)
        val opened = checkNotNull(openStream(http, ContentRepository(http), "101", 720, { true }) { true })
        try { assertEquals(480, opened.track?.width) } finally { opened.video.close() }
        assertEquals(listOf("/high", "/low"), paths.filter { it in setOf("/high", "/low") })
    }
    @Test fun overstated1080pMetadataCanStillPlayItsVerified720pTrack() {
        val paths = mutableListOf<String>()
        val http = http(model(Triple("overstated", 1080, 1920)),
            media = mapOf("/overstated" to (720 to 1280)), paths = paths)
        val opened = checkNotNull(openStream(http, ContentRepository(http), "101", 720, { false }) {
            it?.width == 720
        })
        try { assertEquals(720, opened.track?.width) } finally { opened.video.close() }
        assertFalse(paths.any { it.contains("video_tab") })
    }
    @Test fun overstatedCandidateRemainsReachableAfterPreferredLabelFailsActualSizeCheck() {
        val paths = mutableListOf<String>()
        val model = model(Triple("understated", 720, 1280), Triple("overstated", 1080, 1920))
        val http = http(model, model, mapOf("/understated" to (1080 to 1920),
            "/overstated" to (720 to 1280)), paths)
        val opened = openStream(http, ContentRepository(http), "101", 720, { true }) { true }
        assertNotNull("Metadata must not hide the only candidate within the actual coded-size limit", opened)
        try { assertEquals(720, opened?.track?.width) } finally { opened?.video?.close() }
        assertEquals(listOf("/understated", "/overstated"),
            paths.filter { it in setOf("/understated", "/overstated") })
        assertFalse("A compatible primary candidate needs no extra model lookup", paths.any { it.contains("video_tab") })
    }
    @Test fun rejectedActualTrackUsesOneCompatibleTabModelWithoutRegisteringAgain() {
        val paths = mutableListOf<String>()
        val http = http(model(Triple("primary", 720, 1280)), model(Triple("compatible", 480, 854)),
            mapOf("/primary" to (720 to 1280), "/compatible" to (480 to 854)), paths)
        val opened = openStream(http, ContentRepository(http), "101", 720, { true }) { it?.width == 480 }
        assertNotNull("A compatible real track from the bounded tab fallback must be tried", opened)
        try { assertEquals(480, opened?.track?.width) } finally { opened?.video?.close() }
        assertEquals(1, paths.count { it == "/service/2/device_register/" })
        assertEquals(1, paths.count { it.contains("video_tab") })
    }

    @Test fun multiTierFullHdIsVerifiedAndRetainsLowerQualityWithoutAnExtraRequest() {
        val paths = mutableListOf<String>()
        val http = http(model(Triple("primary", 720, 1280)),
            model(Triple("upgrade", 1080, 1920), Triple("primary", 720, 1280)),
            mapOf("/primary" to (720 to 1280), "/upgrade" to (1080 to 1920)), paths)
        val opened = checkNotNull(openStream(http, ContentRepository(http), "101", 1080, { true }) { true })
        try {
            assertEquals(1080, opened.track?.width)
            assertEquals(setOf(720, 1080), opened.tiers.map { it.quality }.toSet())
            assertFalse(paths.contains("/novel/player/video_model/v1/"))
        } finally { opened.video.close() }
        assertEquals(1, paths.count { it == "/upgrade" })
    }
    @Test fun equivalentFullHdSourcesPreferHardwareWithoutTrustingInaccurateDimensions() {
        val rows = model(Triple("software", 1920, 1080), Triple("hardware", 1920, 1080),
            Triple("light", 1280, 720)).replaceFirst("h265", "h264")
        for (actualHeight in listOf(1080, 720)) {
            val paths = mutableListOf<String>()
            val http = http(rows, rows, mapOf("/software" to (1920 to 1080),
                "/hardware" to (1920 to actualHeight)), paths)
            val opened = checkNotNull(openStream(http, ContentRepository(http), "101", 1080, { true },
                requireFullHd = true, hardwarePreference = { it.url.endsWith("/hardware") }) { true })
            try { assertEquals(1080, opened.track?.height) } finally { opened.video.close() }
            val expected = if (actualHeight == 1080) listOf("/hardware") else listOf("/hardware", "/software")
            assertEquals(expected, paths.filter { it in setOf("/hardware", "/software", "/light") })
        }
    }

    @Test fun fixedFullHdSurvivesSlowPreparationAndIsReusedByPrefetch() {
        val paths = mutableListOf<String>()
        val tiers = model(Triple("light", 720, 1280), Triple("full", 1080, 1920))
        val http = http(tiers, tiers, mapOf("/full" to (1080 to 1920)), paths,
            onMedia = { if (it == "/full" && paths.count { p -> p == it } == 1) Thread.sleep(1600) })
        val repository = ContentRepository(http)
        for (foreground in listOf(true, false)) {
            val opened = checkNotNull(openStream(http, repository, "101", 1080, { true },
                allowIdentityRecovery = foreground, requireFullHd = true) { true })
            try { assertEquals(1080, opened.track?.width) } finally { opened.video.close() }
        }
        assertFalse(paths.contains("/light"))
        assertEquals(2, paths.count { it == "/full" })
    }

    @Test fun fixedFullHdRejectsMissingOrMislabeledTrack() {
        for (advertised in listOf(true, false)) {
            val paths = mutableListOf<String>()
            val fullHd = Triple("full", 1080, 1920)
            val hd = Triple("light", 720, 1280)
            val http = http(model(hd), if (advertised) model(fullHd, hd) else model(hd),
                mapOf("/full" to (720 to 1280)), paths)
            assertThrows(FullHdUnavailable::class.java) {
                openStream(http, ContentRepository(http), "101", 1080, { true }, requireFullHd = true) { true }
            }
            assertFalse(paths.contains("/light"))
        }
    }

    @Test fun fixedFullHdDoesNotSwitchTo720AfterTransportError() {
        val paths = mutableListOf<String>()
        val http = http(model(Triple("primary", 720, 1280)), model(Triple("upgrade", 1080, 1920)),
            mapOf("/primary" to (720 to 1280)), paths, failedMedia = setOf("/upgrade"))
        assertThrows(IOException::class.java) {
            openStream(http, ContentRepository(http), "101", 1080, { true }, requireFullHd = true) { true }
        }
        assertFalse(paths.contains("/primary"))
    }
    @Test fun failedOptionalFullHdProbeDoesNotDiscardWorking720p() {
        val paths = mutableListOf<String>()
        val http = http(model(Triple("primary", 720, 1280)), model(Triple("upgrade", 1080, 1920)),
            mapOf("/primary" to (720 to 1280)), paths, failedMedia = setOf("/upgrade"))
        val opened = checkNotNull(openStream(http, ContentRepository(http), "101", 1080, { true }) { true })
        try { assertEquals(720, opened.track?.width) } finally { opened.video.close() }
        assertEquals(listOf("/upgrade", "/primary"), paths.filter { it in setOf("/upgrade", "/primary") })
    }
    @Test fun optionalProbeDeadlineCancelsOnlyThatRemoteAndKeepsPrimaryUsable() {
        val paths = mutableListOf<String>()
        val http = http(model(Triple("primary", 720, 1280)), model(Triple("upgrade", 1080, 1920)),
            mapOf("/primary" to (720 to 1280)), paths, stalledMedia = setOf("/upgrade"))
        val began = System.nanoTime()
        val opened = checkNotNull(openStream(http, ContentRepository(http), "101", 1080, { true }) { true })
        try {
            assertEquals(720, opened.track?.width)
            assertTrue("Optional probe must not wait for the normal media timeout",
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began) < 3000)
        } finally { opened.video.close() }
        assertEquals(listOf("/upgrade", "/primary"), paths.filter { it in setOf("/upgrade", "/primary") })
    }
    @Test fun cancelledOptionalProbePropagatesCancellationWithoutOpeningPrimary() {
        val scope = RequestScope()
        val paths = mutableListOf<String>()
        val http = http(model(Triple("primary", 720, 1280)), model(Triple("upgrade", 1080, 1920)),
            mapOf("/primary" to (720 to 1280), "/upgrade" to (1080 to 1920)), paths,
            onMedia = { if (it == "/upgrade") scope.cancel() })
        assertThrows(IOException::class.java) {
            scope.run { openStream(http, ContentRepository(http), "101", 1080, { true }) { true } }
        }
        assertEquals(1, paths.count { it == "/upgrade" })
        assertFalse(paths.contains("/primary"))
    }
    @Test fun explicitInterruptionWithoutThreadFlagStopsOptionalFallback() {
        for (problem in listOf(java.io.InterruptedIOException("interrupted"),
            java.util.concurrent.CancellationException("fixture cancellation"))) {
            assertFalse(Thread.currentThread().isInterrupted)
            val paths = mutableListOf<String>()
            val http = http(model(Triple("primary", 720, 1280)), model(Triple("upgrade", 1080, 1920)),
                mapOf("/primary" to (720 to 1280), "/upgrade" to (1080 to 1920)), paths,
                onMedia = { if (it == "/upgrade") throw problem })
            val caught = assertThrows(problem.javaClass) {
                openStream(http, ContentRepository(http), "101", 1080, { true }) { true }?.video?.close()
            }
            assertSame(problem, caught)
            assertFalse(paths.contains("/primary"))
            assertFalse(Thread.currentThread().isInterrupted)
        }
    }
    @Test fun speculativeAndFailedPrimaryRequestsDoNotStartAnotherModelLookup() {
        val paths = mutableListOf<String>()
        val http = http(model(Triple("primary", 720, 1280)), media = mapOf("/primary" to (720 to 1280)), paths = paths)
        val repo = ContentRepository(http)
        checkNotNull(openStream(http, repo, "101", 720, { true }) { true }).video.close()
        assertNull(openStream(http, repo, "101", 720, { true }, allowIdentityRecovery = false) { false })
        assertFalse(paths.any { it.contains("video_tab") })
        val brokenPaths = mutableListOf<String>()
        val broken = http(model(Triple("primary", 720, 1280)), media = emptyMap(), paths = brokenPaths,
            failedMedia = setOf("/primary"))
        assertThrows(IOException::class.java) { openStream(broken, ContentRepository(broken), "101", 720, { true }) { true } }
        assertFalse(brokenPaths.any { it.contains("video_tab") })
    }
}
