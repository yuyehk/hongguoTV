package com.hongguotv.core

import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class DetailRecoveryTest {
    private val selected = Series("101", "选中的第一季", "https://example.test/cover", "简介", "全 2 集", "标签")
    private val directory = """{"code":0,"data":{"item_data_list":[{"item_id":"1001"},{"item_id":"1002"}]}}"""
    private fun repo(web: String, calls: MutableList<String>, status: Int = 200,
                     reply: String = directory, cancel: RequestScope? = null) = ContentRepository(
        OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request(); calls += r.url.encodedPath
            val isWeb = r.url.encodedPath == "/detail"
            if (!isWeb) {
                assertEquals("/reading/bookapi/directory/all_items/v/", r.url.encodedPath)
                assertEquals(selected.id, r.url.queryParameter("book_id"))
                assertNull(r.header("Cookie")); assertNull(r.header("Authorization"))
            } else cancel?.cancel()
            Response.Builder().request(r).protocol(Protocol.HTTP_1_1)
                .code(if (isWeb) status else 200).message("fixture")
                .body((if (isWeb) web else reply).toResponseBody()).build()
        }.build())

    @Test fun missingWebDataRecoversExactDirectoryWithSelectedMetadata() {
        val calls = mutableListOf<String>()
        val result = repo("<html><title>验证码中间页</title></html>", calls).detail(selected)
        assertEquals(selected, result.series)
        assertEquals(listOf("1001", "1002"), result.episodes)
        assertEquals(2, calls.size)
        assertEquals(ResumeTarget(1, 12000), ResumePlayback.target(result.episodes, "1002", 12000, false))
    }
    @Test fun malformedDataAndHttpRejectionDoNotStartDirectoryRecovery() {
        for ((body, status) in listOf("<script>_ROUTER_DATA={" to 200, "denied" to 403)) {
            val calls = mutableListOf<String>()
            assertThrows(IOException::class.java) { repo(body, calls, status).detail(selected) }
            assertEquals(listOf("/detail"), calls)
        }
    }
    @Test fun cancellationStopsBeforeFallback() {
        val calls = mutableListOf<String>(); val scope = RequestScope()
        assertThrows(IOException::class.java) { scope.run { repo("<html/>", calls, cancel = scope).detail(selected) } }
        assertEquals(listOf("/detail"), calls)
    }
    @Test fun incompleteDirectoryCannotReplaceSavedEpisodeIdentities() {
        val calls = mutableListOf<String>()
        assertThrows(IOException::class.java) {
            repo("<html/>", calls, reply = """{"code":0,"data":{"item_data_list":[{"item_id":"1001"}]}}""").detail(selected)
        }
        assertEquals(3, calls.size)
    }
    @Test fun noSelectedMetadataDoesNotInventASeries() {
        val calls = mutableListOf<String>()
        assertThrows(IOException::class.java) { repo("<html/>", calls).detail(selected.id) }
        assertEquals(listOf("/detail"), calls)
    }
}
