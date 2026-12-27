// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import java.nio.ByteBuffer
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class CancelledMediaTest {
    private fun box(name: String, data: ByteArray = byteArrayOf()) =
        ByteBuffer.allocate(8 + data.size).putInt(8 + data.size).put(name.toByteArray()).put(data).array()

    private fun content() = box("ftyp") + box("moov") + box("mdat", ByteArray(640 * 1024) { (it % 239).toByte() })

    @Test fun closingAPreparedEpisodeDropsItsPrefixAndDoesNotAllowPreparationAgain() {
        val file = content()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val limits = chain.request().header("Range")!!.substringAfter("bytes=").split("-").map(String::toInt)
            val end = minOf(limits.last(), file.lastIndex)
            Response.Builder().protocol(Protocol.HTTP_1_1).request(chain.request()).code(206).message("Partial")
                .header("Content-Range", "bytes ${limits.first()}-$end/${file.size}")
                .body(file.copyOfRange(limits.first(), end + 1).toResponseBody()).build()
        }.build()
        val media = RemoteVideo(http, StreamInfo("https://fixture.test/media", null, "1080P"))
        media.prepare()
        assertTrue(media.cachedBytes(0) > 0)
        media.close()
        assertEquals(0, media.cachedBytes(0))
        assertThrows(IOException::class.java) { media.prepare() }
        assertThrows(IOException::class.java) { media.warm() }
        assertThrows(IOException::class.java) { media.read(0, 1) }
    }
}
