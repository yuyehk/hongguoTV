package com.hongguotv.core

import java.io.IOException
import java.io.InterruptedIOException
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Real repository and browsing signature; the final HTTP boundary stays entirely in memory. */
class EpisodeDirectoryTest {
    private val seriesId = "7707078673207151678"
    private val ids = listOf("11111114", "11111112", "11111111", "11111115", "11111113")

    private fun web(values: List<String>? = listOf("v1_a", "v1_b", "v1_c"), count: Int = 5,
                    nestedCount: Int = 0, plannedCount: Int = 0): String {
        val detail = JSONObject().put("series_id", seriesId).put("series_name", "目录测试")
            .put("series_cover", "https://example.test/cover.jpg").put("series_intro", "简介")
            .put("episode_cnt", count).put("series_episode_info", JSONObject()
                .put("episode_cnt", nestedCount).put("episode_total_cnt", plannedCount))
        values?.let { detail.put("vid_list", JSONArray(it)) }
        return "<script>_ROUTER_DATA=" + JSONObject().put("loaderData",
            JSONObject().put("detail_page", JSONObject().put("seriesDetail", detail))) + ";</script>"
    }

    private fun directory(values: List<String> = ids, code: Int? = 0): String = JSONObject()
        .apply { code?.let { put("code", it) } }.put("message", "SUCCESS")
        .put("data", JSONObject().put("item_data_list", JSONArray(values.map {
            JSONObject().put("item_id", it)
        }))).toString()

    private fun repository(requests: MutableList<Request>, reply: (Request) -> String): ContentRepository =
        ContentRepository(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertTrue("Unexpected endpoint, including playback-device registration",
                request.url.encodedPath in setOf("/detail", "/reading/bookapi/directory/all_items/v/"))
            requests += request
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("offline")
                .body(reply(request).toResponseBody()).build()
        }.build())

    @Test fun obfuscatedWebPreviewsResolveTheCompleteOrderedDirectoryAndKeepMetadata() {
        val requests = mutableListOf<Request>()
        val result = repository(requests) {
            if (it.url.encodedPath == "/detail") web() else directory()
        }.detail(seriesId)
        assertEquals(ids, result.episodes)
        assertEquals(seriesId, result.series.id)
        assertEquals("目录测试", result.series.title)
        assertEquals("https://example.test/cover.jpg", result.series.cover)
        assertEquals("简介", result.series.description)
        assertEquals("全 5 集", result.series.badge)
        assertEquals(2, requests.size)
        val request = requests.last()
        assertEquals("GET", request.method)
        assertEquals("api5-normal-sinfonlinea.fqnovel.com", request.url.host)
        assertEquals(seriesId, request.url.queryParameter("book_id"))
        assertEquals("true", request.url.queryParameter("need_version"))
        assertFalse(request.header("x-medusa").isNullOrBlank())
        assertNull(request.body)
        for (name in listOf("Cookie", "Cookie2", "Authorization", "Proxy-Authorization"))
            assertNull(request.header(name))
        assertEquals(ResumeTarget(1, 52_000), ResumePlayback.target(result.episodes, "11111112", 52_000, false))
        assertEquals(ResumeTarget(2, 0), ResumePlayback.target(result.episodes, "11111112", 52_000, true))
    }

    @Test fun completeNumericWebDirectoryNeedsNoAdditionalRequest() {
        val requests = mutableListOf<Request>()
        assertEquals(ids, repository(requests) { web(ids) }.detail(seriesId).episodes)
        assertEquals(listOf("/detail"), requests.map { it.url.encodedPath })
    }

    @Test fun numericButTruncatedWebDirectoryCannotLookLikeACompleteSeason() {
        val requests = mutableListOf<Request>()
        val result = repository(requests) {
            if (it.url.encodedPath == "/detail") web(ids.take(3)) else directory()
        }.detail(seriesId)
        assertEquals(ids, result.episodes)
        assertEquals(2, requests.size)
    }

    @Test fun missingEmptyAndDuplicateWebIdsRecoverWithoutDroppingOrSortingRows() {
        for (values in listOf(null, emptyList(), listOf(ids[0], ids[0], ids[2], ids[3], ids[4]))) {
            val requests = mutableListOf<Request>()
            assertEquals(ids, repository(requests) {
                if (it.url.encodedPath == "/detail") web(values) else directory()
            }.detail(seriesId).episodes)
            assertEquals(2, requests.size)
        }
    }

    @Test fun releasedCountDetectsTruncationWithoutRequiringUnreleasedPlannedEpisodes() {
        for ((count, nested) in listOf(0 to 5, 5 to 0)) {
            val requests = mutableListOf<Request>()
            assertEquals(ids, repository(requests) {
                if (it.url.encodedPath == "/detail") web(ids.take(3), count, nested, 100) else directory()
            }.detail(seriesId).episodes)
            assertEquals(2, requests.size)
        }
        val requests = mutableListOf<Request>()
        assertEquals(ids, repository(requests) { web(ids, 0, 5, 100) }.detail(seriesId).episodes)
        assertEquals(1, requests.size)
    }

    @Test fun alternateSuccessShapesKeepTheReturnedEpisodeOrder() {
        for (body in listOf(directory(code = null), directory().replace("\"code\"", "\"Code\""))) {
            val requests = mutableListOf<Request>()
            assertEquals(ids, repository(requests) {
                if (it.url.encodedPath == "/detail") web() else body
            }.detail(seriesId).episodes)
        }
    }

    @Test fun bothInvalidDirectoriesFailInsteadOfReturningThreePreviewsOrFilteringBadRows() {
        val bodies = listOf("", "<html>error</html>", "{}", directory(code = 100103),
            directory(code = null).replace("SUCCESS", "FAIL"), directory(emptyList()),
            directory(ids.take(3)), directory(listOf(ids[0], ids[0], ids[2], ids[3], ids[4])),
            directory(listOf(ids[0], "v1_bad", ids[2], ids[3], ids[4])),
            """{"code":0,"data":{"item_data_list":[null,{"item_id":"11111111"}]}}""",
            """{"code":0,"data":{"item_data_list":{"item_id":"11111111"}}}""",
            """{"code":0,"data":{"item_data_list":[{"item_id":{"value":"11111111"}}]}}""")
        for (body in bodies) {
            val requests = mutableListOf<Request>()
            val repo = repository(requests) { if (it.url.encodedPath == "/detail") web() else body }
            assertThrows(IOException::class.java) { repo.detail(seriesId) }
            assertEquals("Must use only the two known directory hosts", listOf(
                "hongguoduanju.com", "api5-normal-sinfonlinea.fqnovel.com", "api5-normal-sinfonlineb.fqnovel.com"
            ), requests.map { it.url.host })
        }
    }

    @Test fun emptyPrimaryUsesOnlyOneAlternateHost() {
        val requests = mutableListOf<Request>()
        assertEquals(ids, repository(requests) {
            when {
                it.url.encodedPath == "/detail" -> web()
                it.url.host == "api5-normal-sinfonlinea.fqnovel.com" -> ""
                else -> directory()
            }
        }.detail(seriesId).episodes)
        assertEquals(3, requests.size)
        assertEquals("api5-normal-sinfonlineb.fqnovel.com", requests.last().url.host)
    }

    @Test fun navigationCancellationStopsBeforeAnyAlternateHost() {
        val scope = RequestScope()
        val requests = mutableListOf<Request>()
        val repo = repository(requests) {
            if (it.url.encodedPath == "/detail") web() else { scope.cancel(); "" }
        }
        assertThrows(IOException::class.java) { scope.run { repo.detail(seriesId) } }
        assertEquals(2, requests.size)
    }

    @Test fun explicitInterruptedIoIsNotRetriedOnAnotherHost() {
        val requests = mutableListOf<Request>()
        val repo = repository(requests) {
            if (it.url.encodedPath == "/detail") web() else throw InterruptedIOException("interrupted")
        }
        assertThrows(InterruptedIOException::class.java) { repo.detail(seriesId) }
        assertEquals(2, requests.size)
    }
    @Test fun directory101104IsActionableWithoutReflectingUntrustedServiceText() {
        for (key in listOf("code", "Code")) {
            val error = assertThrows(IOException::class.java) {
                EpisodeDirectory.parse("""{"$key":101104,"message":"untrusted https://private.test/?token=bad"}""", 5)
            }
            assertEquals("EpisodeDirectoryUnavailableException", error.javaClass.simpleName)
            assertTrue(error.message.orEmpty().contains("101104"))
            assertFalse(error.message.orEmpty().contains("private.test"))
            assertFalse(error.message.orEmpty().contains("untrusted"))
        }
    }

    @Test fun directory101104OnOneHostCanRecoverOnTheKnownAlternate() {
        val requests = mutableListOf<Request>()
        assertEquals(ids, repository(requests) {
            when {
                it.url.encodedPath == "/detail" -> web()
                it.url.host == "api5-normal-sinfonlinea.fqnovel.com" -> """{"code":101104}"""
                else -> directory()
            }
        }.detail(seriesId).episodes)
        assertEquals(3, requests.size)
    }

    @Test fun bothDirectoryHosts101104AreNotReportedAsAReasonToRetryTheSameItem() {
        val requests = mutableListOf<Request>()
        val error = assertThrows(IOException::class.java) {
            repository(requests) { if (it.url.encodedPath == "/detail") web() else """{"code":101104}""" }
                .detail(seriesId)
        }
        assertEquals("EpisodeDirectoryUnavailableException", error.javaClass.simpleName)
        assertFalse(error.message.orEmpty().contains("稍后重试"))
        assertEquals(3, requests.size)
    }

    @Test fun mixedTransientAnd101104RemainsRetryableAndRetainsBothCauses() {
        for (primaryUnavailable in listOf(false, true)) {
            val requests = mutableListOf<Request>()
            val error = assertThrows(IOException::class.java) {
                repository(requests) {
                    if (it.url.encodedPath == "/detail") web()
                    else if ((it.url.host == "api5-normal-sinfonlinea.fqnovel.com") == primaryUnavailable)
                        """{"code":101104}"""
                    else throw java.net.SocketTimeoutException("offline timeout")
                }.detail(seriesId)
            }
            assertEquals("IOException", error.javaClass.simpleName)
            assertTrue(error.message.orEmpty().contains("稍后重试"))
            assertEquals(1, error.suppressed.size)
            assertEquals(3, requests.size)
        }
    }

}
