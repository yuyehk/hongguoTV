// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Search has its own anonymous registration; account and playback identities never rotate here. */
internal class SearchSession(http: OkHttpClient, private val clock: () -> Long) {
    data class Profile(val values: Map<String, String>, val cookie: String, val signer: Signer)
    private data class AnonymousCookie(val value: String)
    private var ready: Profile? = null
    private val sensitiveHeaders = setOf("cookie", "cookie2", "authorization", "proxy-authorization",
        "x-tt-token", "x-ss-token", "x-tt-passport-csrf-token", "x-ss-cookie", "x-cookie")

    val transport: OkHttpClient = http.newBuilder().cookieJar(CookieJar.NO_COOKIES)
        .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE).cache(null)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(5, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .addNetworkInterceptor { chain ->
            val original = chain.request()
            val clean = original.newBuilder()
            original.headers.names().filter { it.lowercase() in sensitiveHeaders }.forEach(clean::removeHeader)
            original.tag(AnonymousCookie::class.java)?.value?.takeIf { it.isNotBlank() }
                ?.let { clean.header("Cookie", it) }
            chain.proceed(clean.build())
        }.build()

    @Synchronized fun profile(): Profile {
        RequestScope.ensureActive()
        ready?.let { return it }
        val device = VendorConstants.device + mapOf("cdid" to UUID.randomUUID().toString(),
            "openudid" to UUID.randomUUID().toString().replace("-", "").take(16))
        val now = clock()
        val body = DeviceRegister.payload(device, now)
        val request = Request.Builder().url(DeviceRegister.url()).post(body.toRequestBody())
            .apply { DeviceRegister.headers(body, device, now).forEach { (key, value) -> header(key, value) } }
            .build()
        val registered = RequestScope.execute(transport.newCall(request)) { response ->
            if (!response.isSuccessful) throw ContentHttpException(response.code)
            val source = response.body?.source() ?: throw IOException("匿名搜索设备注册失败")
            if (source.request(256 * 1024L + 1)) throw IOException("匿名搜索设备响应过大")
            DeviceRegister.parse(source.readUtf8(), response.headers("Set-Cookie"))
                ?: throw IOException("匿名搜索设备注册失败")
        }
        RequestScope.ensureActive()
        if (!registered.deviceId.matches(Regex("[1-9][0-9]{0,29}")) ||
            !registered.installId.matches(Regex("[1-9][0-9]{0,29}"))) throw IOException("匿名搜索设备注册失败")
        val values = device.toMutableMap().apply {
            put("device_id", registered.deviceId)
            put("iid", registered.installId)
            for (key in listOf("version_code", "manifest_version_code", "update_version_code", "pv_player"))
                put(key, "72232")
            put("version_name", "7.2.2.32")
        }
        val cookie = registered.cookies.filter { (name, value) ->
            name in setOf("install_id", "ttreq", "store-region", "store-region-src") &&
                value.none { it <= ' ' || it == ';' || it.code >= 127 }
        }.entries.joinToString("; ") { (name, value) -> "$name=$value" }
        return Profile(values, cookie, Signer(clock, values)).also { ready = it }
    }

    fun fetch(signed: Signer.Request, identity: Profile): String {
        RequestScope.ensureActive()
        val request = Request.Builder().url(signed.url)
            .header("User-Agent", VendorConstants.APP_UA)
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .apply { signed.headers.forEach { (key, value) -> header(key, value) } }
            .tag(AnonymousCookie::class.java, AnonymousCookie(identity.cookie))
            .apply { if (identity.cookie.isNotBlank()) header("Cookie", identity.cookie) }
            .build()
        return RequestScope.execute(transport.newCall(request)) { response ->
            if (!response.isSuccessful) throw ContentHttpException(response.code)
            val source = response.body?.source() ?: return@execute ""
            if (source.request(4 * 1024 * 1024L + 1)) throw IOException("搜索响应过大")
            source.readUtf8().also { RequestScope.ensureActive() }
        }
    }
}
