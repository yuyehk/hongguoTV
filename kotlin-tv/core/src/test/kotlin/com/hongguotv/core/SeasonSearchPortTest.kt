// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class SeasonSearchPortTest {
    @Test fun onlySuccessfulCombinedFirstPagesAreWarmAndExpiryAlsoHandlesClockRollback() {
        var requests = 0
        var now = 60_000L
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            requests++
            val url = chain.request().url
            val rows = when (url.queryParameter("query")) {
                "空页" -> "[]"
                else -> """[{"series_id":"71","series_title":"云海","genre":0}]"""
            }
            Response.Builder().protocol(Protocol.HTTP_1_1).request(chain.request()).code(200)
                .message("OK").body("""{"searchList":$rows,"hasMore":true}""".toResponseBody()).build()
        }.build()
        val repo = ContentRepository(http) { now }
        repeat(2) { assertTrue(repo.searchAll("云海").hasMore) }
        assertEquals(1, requests)
        repeat(2) { repo.searchAll("空页") }
        repeat(2) { repo.searchAll("云海", page = 2) }
        repeat(2) { repo.searchAll("云海", type = ContentType.entries.first()) }
        assertEquals(7, requests)
        now += 61_000
        repo.searchAll("云海")
        now -= 1
        repo.searchAll("云海")
        assertEquals(9, requests)
        val canceled = RequestScope().also { it.cancel() }
        assertThrows(java.io.IOException::class.java) { canceled.run { repo.searchAll("云海") } }
        assertEquals(9, requests)
    }

    @Test fun returningToASuggestionPrefixDoesNotRepeatARequestOrCacheAnEmptyList() {
        val requested = mutableListOf<String>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val query = chain.request().url.queryParameter("query")!!
            requested += query
            val list = if (query == "云") """[{"name":"云海"}]""" else "[]"
            Response.Builder().protocol(Protocol.HTTP_1_1).request(chain.request()).code(200)
                .message("OK").body("""{"suggest_list":$list}""".toResponseBody()).build()
        }.build()
        val repo = ContentRepository(http)
        repeat(2) {
            assertEquals(listOf("云海"), repo.searchSuggestions(" 云 "))
            assertTrue(repo.searchSuggestions("云雨").isEmpty())
        }
        assertEquals(listOf("云", "云雨", "云雨"), requested)
    }

    @Test fun firstPageFillsMissingSeasonsFromOneOfficialFamilyAndKeepsCursor() {
        var lookups = 0
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val body = if (chain.request().url.encodedPath == "/api/search/result") {
                """{"pageNum":1,"hasMore":true,"searchList":[
                   {"series_id":"7","series_title":"云海第七季"},{"series_id":"90","series_title":"云海之上第一季"}
                ]}"""
            } else {
                lookups++
                assertEquals("7", chain.request().url.queryParameter("book_id"))
                """{"code":0,"data":[{"show_type":547,"video_data":[
                   {"series_id":"1","title":"云海第一季","episode_cnt":6,"content_type":1004},
                   {"series_id":"3","title":"云海第三季","episode_cnt":4,"content_type":1004},
                   {"series_id":"4","title":"云海第四季","content_type":1007},
                   {"series_id":"5","title":"另一部剧第五季","episode_cnt":3,"content_type":1004}
                ]}]}"""
            }
            Response.Builder().protocol(Protocol.HTTP_1_1).request(chain.request()).code(200)
                .message("OK").body(body.toResponseBody()).build()
        }.build()
        val repo = ContentRepository(http)
        repeat(2) {
            val page = repo.searchAll("云海")
            assertEquals(listOf("1", "3", "7", "90"), page.items.map { it.id })
            assertTrue(page.hasMore)
        }
        assertEquals(1, lookups)
    }

    @Test fun optionalExpansionTimeoutPreservesResultsButCancellationPropagates() {
        val scope = RequestScope()
        var cancel = false
        val repo = ContentRepository(OkHttpClient.Builder().addInterceptor { chain ->
            if (chain.request().url.encodedPath != "/api/search/result") {
                if (cancel) scope.cancel()
                throw java.io.InterruptedIOException("timeout")
            }
            Response.Builder().protocol(Protocol.HTTP_1_1).request(chain.request()).code(200)
                .message("OK").body("""{"searchList":[{"series_id":"7","series_title":"云海第七季"}]}""".toResponseBody()).build()
        }.build())
        assertEquals("7", repo.searchAll("云海").items.single().id)
        cancel = true
        assertThrows(java.io.IOException::class.java) { scope.run { repo.searchAll("云海") } }
    }

    @Test fun matchingSeasonsStayTogetherInNumericOrderWithoutMixingTitles() {
        val rows = listOf(
            Series("10", "云海第十季"), Series("91", "云海之外"), Series("2", "云海第２季"),
            Series("1", "云海第一季"), Series("92", "云海之外第二季"), Series("12", "云海第十二季")
        )
        assertEquals(listOf("1", "2", "10", "12", "91", "92"),
            SearchPayload.prioritize(rows, "云海").map { it.id })
        assertEquals(listOf("2", "1", "10", "12", "91", "92"),
            SearchPayload.prioritize(rows, "云海第二季").map { it.id })
    }

    @Test fun websiteResultsExpandArrayCellsWithIndependentIdsAndGenres() {
        val body = """{"pageNum":1,"hasMore":true,"searchList":[
            {"video_data":[{"series_id":"3","series_title":"云海第三季","genre":"205"},
                {"series_id":"9","series_title":"云海传","genre":"203"},
                {"series_id":"1","series_name":"云海第一季","genre":"205"}]},
            {"video_data":{"series_id":"3","series_name":"云海第三季","genre":"205"}}
        ]}"""
        val repo = ContentRepository(OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().protocol(Protocol.HTTP_1_1).request(chain.request()).code(200)
                .message("OK").body(body.toResponseBody()).build()
        }.build())
        val comic = repo.searchAll("云海", type = ContentType.COMIC)
        assertEquals(listOf("1", "3"), comic.items.map { it.id })
        assertEquals(listOf("9"), repo.searchAll("云海", type = ContentType.SHORT).items.map { it.id })
        assertTrue(comic.hasMore)
    }

    @Test fun aSeasonLabelNeverReplacesTheFullTitleOfASibling() {
        val body = """{"code":0,"search_tabs":[{"tab_type":19,"data":[{"video_data":[
            {"series_id":"2","series_name":"第2季","series_title":"云海第二季","episode_cnt":3},
            {"series_id":"1","series_name":"云海第一季","title":"第1季","episode_cnt":8}
        ]}]}]}"""
        assertEquals(listOf("云海第一季","云海第二季"),
            SearchPayload.parse(body, ContentType.COMIC, "云海").items.map { it.title })
    }

    @Test fun appCellsIgnoreDisabledEntriesAndKeepPlayableSiblings() {
        val body = """{"code":0,"search_tabs":[{"tab_type":19,"data":[{"video_data":[
            {"series_id":"2","title":"云海第二季","disable_play":true},
            {"series_id":"1","title":"云海第一季","episode_cnt":8},
            {"series_id":"3","title":"云海第三季","content_type":1007}
        ]}]}]}"""
        assertEquals(listOf("1"), SearchPayload.parse(body, ContentType.COMIC, "云海").items.map { it.id })
    }
}
