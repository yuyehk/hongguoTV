// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CatalogRecoveryTest {
    private val selected = Series("101", "第一季", badge = "共 2 集")
    private val directory = """{"code":0,"data":{"item_data_list":[{"item_id":"202"},{"item_id":"201"}]}}"""
    private val path = "/reading/bookapi/directory/all_items/v/"
    private val discovery = "/reading/distribution/category/landpage/v/"
    private val shortHome = """_ROUTER_DATA={"loaderData":{"category_page":{"recommendList":[{"series_id":"7","series_name":"短剧"}]}}}"""
    private val calls = mutableListOf<Request>()
    private fun repo(reply: (Request) -> Pair<Int,String>) = ContentRepository(
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            calls += request
            val (status, body) = reply(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(status).message("fixture").body(body.toResponseBody()).build()
        }.build()
    )

    private fun card(genre: String, id: String, more: Boolean = false): String =
        """{"code":0,"data":{"selector_rows":[{"type":"genre","items":[{"selector_item_id":"$genre","show_name":"类型"}]}],
            "video_data":[{"series_id":"$id","title":"剧名","episode_cnt":2}],
            "next_offset":24,"session_id":"session-$genre","has_more":$more}}"""

    @Test fun timeoutOnSelectedDetailUsesIndependentDirectoryAndKeepsResumeIdentity() {
        val r = repo { request ->
            if (request.url.encodedPath == "/detail") throw SocketTimeoutException()
            assertEquals(path, request.url.encodedPath)
            assertEquals("101", request.url.queryParameter("book_id"))
            assertNull(request.header("Cookie"))
            assertNull(request.header("Authorization"))
            200 to directory
        }
        val d = r.detail(selected)
        assertEquals(selected, d.series)
        assertEquals(listOf("202","201"), d.episodes)
        assertEquals(ResumeTarget(1, 9000), ResumePlayback.target(d.episodes, "201", 9000, false))
        assertEquals(2, calls.size)
    }

    @Test fun knownSelectionRecoversAnEmptyBodySoftFailureOrMissingDetailObject() {
        for (web in listOf(200 to "", 444 to "", 503 to "", 200 to """_ROUTER_DATA={"loaderData":{}}""")) {
            calls.clear()
            val result = repo { if (it.url.encodedPath == "/detail") web else 200 to directory }.detail(selected)
            assertEquals(listOf("202", "201"), result.episodes)
            assertEquals(2, calls.size)
        }
    }

    @Test fun explicitRejectionAndCancellationDoNotStartOtherRequests() {
        for (status in listOf(401,403,404,429,451)) {
            calls.clear()
            val r = repo { status to "" }
            assertThrows(ContentHttpException::class.java) { r.detail(selected) }
            assertThrows(ContentHttpException::class.java) { r.home(1,ContentType.SHORT) }
            assertEquals(2, calls.size)
        }
        calls.clear()
        val cancelled = repo { throw InterruptedIOException("请求已取消") }
        assertThrows(InterruptedIOException::class.java) { cancelled.detail(selected) }
        assertThrows(InterruptedIOException::class.java) { cancelled.home(1,ContentType.COMIC) }
        assertEquals(2, calls.size)
    }

    @Test fun scopeCancellationWinsEvenIfTransportReportsTimeout() {
        val scope = RequestScope()
        val r = repo { scope.cancel(); throw SocketTimeoutException() }
        assertThrows(IOException::class.java) { scope.run { r.detail(selected) } }
        assertEquals(1, calls.size)
    }

    @Test fun webFailureCannotTriggerDirectoryWhenMetadataIsUnavailable() {
        val r = repo { throw UnknownHostException() }
        assertThrows(UnknownHostException::class.java) { r.detail(selected.id) }
        assertThrows(UnknownHostException::class.java) { r.detail(selected.copy(title = " ")) }
        assertEquals(2, calls.size)
    }

    @Test fun recoveryRequiresTheFullCountProvidedByDiscovery() {
        val r = repo { if (it.url.encodedPath == "/detail") 200 to "<html/>" else 200 to directory }
        assertThrows(IOException::class.java) { r.detail(selected.copy(badge = "共 3 集")) }
        assertEquals(3, calls.size)
    }

    @Test fun timeoutInBothDirectoryHostsDoesNotRetryTheWebOrRestartTheLoop() {
        val web = """_ROUTER_DATA={"loaderData":{"detail_page":{"seriesDetail":{"series_id":"101","series_name":"第一季","episode_cnt":2}}}}"""
        val r = repo { if (it.url.encodedPath == "/detail") 200 to web else throw SocketTimeoutException() }
        assertThrows(IOException::class.java) { r.detail(selected) }
        assertEquals(listOf("/detail", path, path), calls.map { it.url.encodedPath })
    }

    @Test fun wholeCallDeadlineCanRecoverOnTheSecondDirectoryHost() {
        val r = repo {
            if (calls.size < 3) throw InterruptedIOException("timeout")
            200 to directory
        }
        assertEquals(listOf("202", "201"), r.detail(selected).episodes)
        assertEquals(listOf("hongguoduanju.com", "api5-normal-sinfonlinea.fqnovel.com",
            "api5-normal-sinfonlineb.fqnovel.com"), calls.map { it.url.host })
    }

    @Test fun aCancelledScopeMustNotTreatTheDeadlineAsPermissionToContinue() {
        val scope = RequestScope()
        val r = repo {
            if (it.url.encodedPath == "/detail") 200 to "<html/>"
            else { scope.cancel(); throw InterruptedIOException("timeout") }
        }
        assertThrows(IOException::class.java) { scope.run { r.detail(selected) } }
        assertEquals(listOf("/detail", path), calls.map { it.url.encodedPath })
    }

    @Test fun metadataForAnotherSeriesCannotReplaceSelectedEpisodeIds() {
        val web = """_ROUTER_DATA={"loaderData":{"detail_page":{"seriesDetail":{"series_id":"909","series_name":"其他剧","vid_list":["1","2"]}}}}"""
        val r = repo {
            if (it.url.encodedPath == "/detail") 200 to web
            else {
                assertEquals("101", it.url.queryParameter("book_id"))
                200 to directory
            }
        }
        assertEquals(Detail(selected, listOf("202", "201")), r.detail(selected))
    }

    @Test fun homeRecoveryKeepsGenreAndFollowsItsOwnCursorUntilRefresh() {
        var restored = false
        val r = repo { request ->
            when (request.url.encodedPath) {
                discovery -> {
                    val body = JSONObject(Buffer().apply { request.body!!.writeTo(this) }.readUtf8())
                    val genre = body.getJSONObject("select_items").getJSONArray("genre").getString(0)
                    val second = body.getInt("offset") == 24
                    assertEquals(if (second) "session-$genre" else "", body.getString("session_id"))
                    200 to card(genre, (if (genre == "comic_series") "30" else "40") + if (second) "2" else "1", !second)
                }
                "/category" -> if (restored) 200 to shortHome else throw UnknownHostException()
                "/rank/hot-comic-drama" -> 444 to ""
                else -> error(request.url.encodedPath)
            }
        }
        assertEquals("301", r.home(1, ContentType.COMIC).items.single().id)
        assertTrue(r.home(1, ContentType.SHORT).hasMore)
        assertEquals("302", r.home(2, ContentType.COMIC).items.single().id)
        assertEquals("402", r.home(2, ContentType.SHORT).items.single().id)
        assertEquals(6, calls.size)
        restored = true
        assertEquals("7", r.home(1, ContentType.SHORT).items.single().id)
        assertEquals("7", r.home(2, ContentType.SHORT).items.single().id)
    }

    @Test fun emptyWebShellRecoversButABrokenDirectoryDoesNotLookLikeAnEmptyHome() {
        val r = repo { if (it.url.encodedPath == discovery) 200 to card("short_play","41") else 200 to "<html/>" }
        assertEquals("41", r.home(1,ContentType.SHORT).items.single().id)
        calls.clear()
        val failed = repo { if (it.url.encodedPath == discovery) 200 to "{}" else 200 to "<html/>" }
        assertThrows(IOException::class.java) { failed.home(1,ContentType.SHORT) }
        assertEquals(2,calls.size)
    }

    @Test fun missingOrEmptyFirstPageCanRecoverWithoutSubstitutingPageOneForLaterPages() {
        for (body in listOf("""_ROUTER_DATA={"loaderData":{}}""",
            """_ROUTER_DATA={"loaderData":{"category_page":{"recommendList":[]}}}""")) {
            val r = repo { if (it.url.encodedPath == discovery) 200 to card("short_play", "42") else 200 to body }
            assertEquals("42", r.home(1, ContentType.SHORT).items.single().id)
        }
        calls.clear()
        val r = repo { throw SocketTimeoutException() }
        assertThrows(SocketTimeoutException::class.java) { r.home(2, ContentType.SHORT) }
        assertEquals(1, calls.size)
    }

    @Test fun failedHomeRefreshPreservesTheExistingContinuation() {
        var failRefresh = false
        val r = repo { request ->
            if (request.url.encodedPath != discovery) throw SocketTimeoutException()
            val body = JSONObject(Buffer().apply { request.body!!.writeTo(this) }.readUtf8())
            when {
                body.getInt("offset") == 24 -> 200 to card("comic_series", "62")
                failRefresh -> 503 to ""
                else -> 200 to card("comic_series", "61", more = true)
            }
        }
        assertTrue(r.home(1, ContentType.COMIC).hasMore)
        failRefresh = true
        assertThrows(IOException::class.java) { r.home(1, ContentType.COMIC) }
        assertEquals("62", r.home(2, ContentType.COMIC).items.single().id)
        assertEquals(5, calls.size)
    }
}
