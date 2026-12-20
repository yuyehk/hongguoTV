// SPDX-License-Identifier: GPL-3.0-only
// Adapted from N3urda/hongguoTV 6672b55 and tsukiyo-zero/hongguoTV 0236976.
// Bodyless video_tab recovery adapted from jackotom/hongguo-drama 92df757.
// Current App profile and VOD negotiation adapted from N3urda/hongguoTV ef328f3.
package com.hongguotv.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

internal data class MobileSignedRequest(val url: String, val headers: Map<String, String>)
internal fun interface MobilePlaybackSigner {
    fun sign(url: String, body: ByteArray?, device: Map<String, String>): MobileSignedRequest
}

internal object MobilePlayback {
    private val tabHosts = listOf("api5-normal-sinfonlineb.fqnovel.com", "api5-normal-hl.fqnovel.com", "api5-normal-lf.fqnovel.com")
    /** One foreground model attempt, shared by all fixed routes and VOD negotiation. */
    private class Budget(private val original: OkHttpClient, millis: Long = 8000) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis)
        fun http(maxMillis: Long = 8000): OkHttpClient {
            RequestScope.ensureActive()
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remaining <= 0) throw InterruptedIOException("deadline reached")
            val configured = original.callTimeoutMillis.toLong().takeIf { it > 0 } ?: maxMillis
            return original.newBuilder().callTimeout(minOf(remaining, maxMillis, configured), TimeUnit.MILLISECONDS).build()
        }
    }
    private val v5Signer by lazy { MobileV5Signer() }
    val signer = MobilePlaybackSigner { url, body, _ ->
        val parsed = url.toHttpUrl()
        val values = parsed.queryParameterNames.associateWith { parsed.queryParameter(it)!! }
        val signed = v5Signer.signPlayback(parsed.newBuilder().query(null).build().toString(), values, body, values.getValue("_rticket").toLong())
        MobileSignedRequest(signed.url, signed.headers)
    }

    /** Copy the transport, never modify a shared cookie jar or its account state. */
    fun anonymousHttp(http: OkHttpClient): OkHttpClient = http.newBuilder()
        .cookieJar(CookieJar.NO_COOKIES)
        .authenticator(okhttp3.Authenticator.NONE).proxyAuthenticator(okhttp3.Authenticator.NONE)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .addNetworkInterceptor { chain ->
            val clean = chain.request().newBuilder()
            for (name in listOf("Cookie", "Cookie2", "Authorization", "Proxy-Authorization", "x-tt-token", "x-ss-token")) clean.removeHeader(name)
            chain.proceed(clean.build())
        }
        .build()

    fun model(id: String, device: Map<String, String>, http: OkHttpClient,
              signer: MobilePlaybackSigner, now: Long, allowFallback: Boolean = true, preferTab: Boolean = false): JSONObject {
        require(id.matches(Regex("[0-9]{1,30}")))
        RequestScope.ensureActive()
        val budget = Budget(http, if (allowFallback) 8000 else 2000)
        fun playable(model: JSONObject): JSONObject {
            RequestScope.ensureActive()
            // No new request or remaining-time check is needed for an already usable response.
            if (!model.has("video_list") || PlaybackModels.renditions(model).isNotEmpty()) return model
            return requirePlayable(compatibleModel(model, budget.http(), budget.deadline))
        }
        // Adapted from jackotom/hongguo-drama v10.0.1. The multi-tier route can supply
        // Full HD directly. Count it against the same deadline and never probe that host twice.
        var tabFailure: IOException? = null
        if (preferTab) {
            val tab = try { videoTabModel(id, device, budget.http(2000), signer, now) }
            catch (failure: IOException) {
                rethrowCancellation(failure)
                if (!allowFallback || (failure !is EmptyPlaybackResponseException && !modelTimedOut(failure))) throw failure
                tabFailure = failure
                null
            }
            if (tab != null) {
                try { return playable(tab) }
                catch (failure: IOException) {
                    rethrowCancellation(failure)
                    if (!allowFallback || !codecFailure(failure)) throw failure
                    tabFailure = failure
                }
            }
        }
        var primaryFailure: IOException? = null
        val primary = try { playerModel(id, device, budget.http(3500), signer, now) }
        catch (failure: IOException) {
            RequestScope.ensureActive()
            if (!allowFallback || (failure !is EmptyPlaybackResponseException && !modelTimedOut(failure))) throw failure
            primaryFailure = failure
            null
        }
        if (primary != null) {
            try { return playable(primary) }
            catch (failure: IOException) {
                RequestScope.ensureActive()
                if (!allowFallback || preferTab || !codecFailure(failure)) throw failure
                // A valid single-episode response can have no native codec while the tab has one.
                // This is codec recovery on the same identity, never session/SDK recovery.
                try { return playable(videoTabModel(id, device, budget.http(), signer, now)) }
                catch (alternate: IOException) {
                    rethrowCancellation(alternate)
                    // A rejected recovery must stop; an unusable optional model must not erase
                    // the original codec classification used by the bounded episode-skip policy.
                    if (alternate is PlaybackSourceException && alternate.reason in setOf(
                        PlaybackSourceException.Reason.HTTP_REJECTED, PlaybackSourceException.Reason.REJECTED)) throw alternate
                    failure.addSuppressed(alternate)
                    throw failure
                }
            }
        }
        val failures = mutableListOf(checkNotNull(primaryFailure))
        tabFailure?.let { failures += it }
        for (host in if (preferTab) tabHosts.drop(1) else tabHosts) {
            val tab = try { videoTabModel(id, device, budget.http(2000), signer, now, host) }
            catch (failure: IOException) {
                RequestScope.ensureActive()
                if (failure !is EmptyPlaybackResponseException && !modelTimedOut(failure)) throw failure
                failures += failure
                continue
            }
            try { return playable(tab) }
            catch (failure: IOException) {
                RequestScope.ensureActive()
                if (!codecFailure(failure)) throw failure
                // One single-episode request on the successful tab host can offer a different codec.
                try { return playable(playerModel(id, device, budget.http(), signer, now, host)) }
                catch (empty: EmptyPlaybackResponseException) {
                    throw PlaybackSourceException(PlaybackSourceException.Reason.NO_PLAYABLE_SOURCE).apply { addSuppressed(failure); addSuppressed(empty) }
                }
            }
        }
        // A timeout is not evidence that an identity expired; only five truly empty models are.
        failures.firstOrNull { modelTimedOut(it) || codecFailure(it) }?.let { throw it }
        // Keep the empty-response classification limited to model HTTP responses, not empty VOD.
        val last = playerModel(id, device, budget.http(), signer, now, tabHosts.last())
        return playable(last)
    }

    private fun modelTimedOut(failure: IOException) = failure is SocketTimeoutException ||
        failure is InterruptedIOException && failure.message in setOf("timeout", "deadline reached")

    private fun rethrowCancellation(failure: IOException) {
        RequestScope.ensureActive()
        if (failure is InterruptedIOException && !modelTimedOut(failure)) throw failure
    }

    private fun codecFailure(failure: IOException) = failure is IncompatibleStreamException ||
        failure is PlaybackSourceException && failure.reason == PlaybackSourceException.Reason.NO_PLAYABLE_SOURCE

    private fun requirePlayable(model: JSONObject): JSONObject {
        // URL-only older models keep their existing authorized-URL parser in ContentRepository.
        if (!model.has("video_list") || PlaybackModels.renditions(model).isNotEmpty()) return model
        if (PlaybackModels.incompatibleInline(model)) throw IncompatibleStreamException()
        throw PlaybackSourceException(PlaybackSourceException.Reason.NO_PLAYABLE_SOURCE)
    }

    private fun query(device: Map<String, String>) = linkedMapOf(
        "aid" to "8662", "app_name" to "novelread", "version_code" to "74732", "version_name" to "7.4.7.32",
        "update_version_code" to "74732", "manifest_version_code" to "74732", "os" to "android", "ssmix" to "a",
        "channel" to "update_64", "device_platform" to "android", "device_type" to "25053RT47C", "device_brand" to "Redmi",
        "os_version" to "16", "os_api" to "36", "ac" to "wifi", "language" to "zh", "host_abi" to "arm64-v8a",
        "iid" to device.getValue("iid"), "cdid" to device.getValue("cdid"), "device_id" to device.getValue("device_id"),
    )

    private fun videoTabModel(id: String, device: Map<String, String>, http: OkHttpClient,
                              signer: MobilePlaybackSigner, now: Long, host: String = tabHosts.first()): JSONObject {
        val query = query(device) + linkedMapOf("video_id" to id, "video_id_type" to "0",
            "device_level" to "1", "need_all_video_definition" to "1", "need_mp4_align" to "0",
            "use_os_player" to "0", "video_platform" to "1024", "source" to "0",
            "from_video_id" to "", "_rticket" to now.toString())
        val url = "https://$host/reading/bookapi/video_tab/multi_video_model/v1/"
            .toHttpUrl().newBuilder().apply { query.forEach { (key, value) -> addQueryParameter(key, value) } }.build()
        val signed = signer.sign(url.toString(), null, device)
        val request = Request.Builder().url(signed.url).get()
            .header("User-Agent", "com.phoenix.read/73932 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3; Cronet/TTNetVersion:04657795 2026-01-23 QuicVersion:c67e9834 2025-09-08)")
            .header("Accept", "application/json; charset=utf-8")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
        // A bodyless player request carries only V5 signature headers, never POST metadata or cookies.
        signed.headers.filterKeys { it.lowercase() in setOf("x-khronos", "x-helios", "x-medusa") }
            .forEach { (key, value) -> request.header(key, value) }
        return readModel(request.build(), id, http)
    }

    private fun playerModel(id: String, device: Map<String, String>, http: OkHttpClient,
                            signer: MobilePlaybackSigner, now: Long, host: String = "reading.snssdk.com"): JSONObject {
        val query = query(device) + ("_rticket" to now.toString())
        val url = "https://$host/novel/player/video_model/v1/"
            .toHttpUrl().newBuilder().apply { query.forEach { (key, value) -> addQueryParameter(key, value) } }.build()
        val json = JSONObject().put("video_id", id).put("video_id_type", 0).put("device_level", 4)
            .put("need_all_video_definition", true).put("need_mp4_align", false).put("use_os_player", false)
            .put("video_platform", 1024).put("source", 4).put("from_video_id", "")
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }
        val bytes = output.toByteArray()
        val signed = signer.sign(url.toString(), bytes, device)
        val request = Request.Builder().url(signed.url)
            .header("User-Agent", System.getProperty("http.agent", "okhttp/4.12.0"))
            .header("Accept", "application/json")
        signed.headers.filterKeys { it.lowercase() in setOf("x-khronos", "x-helios", "x-medusa") }
            .forEach { (key, value) -> request.header(key, value) }
        // Stub and encoding must describe the exact compressed bytes passed to the signer.
        request.header("Content-Encoding", "gzip").header("x-ss-stub", digest("MD5", bytes).hex().uppercase())
            .post(bytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
        RequestScope.ensureActive()
        return readModel(request.build(), id, http, single = true)
    }

    private fun readModel(request: Request, id: String, http: OkHttpClient, single: Boolean = false): JSONObject {
        RequestScope.ensureActive()
        return RequestScope.execute(anonymousHttp(http).newCall(request)) { response ->
            if (!response.isSuccessful) throw PlaybackSourceException(PlaybackSourceException.Reason.HTTP_REJECTED, response.code)
            val text = boundedText(response, 2 * 1024 * 1024L)
            if (text.isBlank()) {
                if (!response.header("Retry-After").isNullOrBlank()) throw IOException("播放服务繁忙，请稍后重试")
                throw EmptyPlaybackResponseException()
            }
            val root = try { JSONObject(text) } catch (_: org.json.JSONException) {
                throw PlaybackSourceException(PlaybackSourceException.Reason.INVALID_RESPONSE)
            }
            PlaybackModels.checkStatus(root)
            val data = root.optJSONObject("data") ?: throw PlaybackSourceException(PlaybackSourceException.Reason.INVALID_RESPONSE)
            // Only the flat single-episode endpoint binds an unkeyed model to its exact request.
            // Batch/tab responses continue to require the requested ID; never pick another entry.
            if (single && data.has("video_model")) {
                if (data.has("video_id") && data.optString("video_id") != id)
                    throw PlaybackSourceException(PlaybackSourceException.Reason.NO_PLAYABLE_SOURCE)
                return@execute PlaybackModels.objectValue(data.opt("video_model"))
                    ?: throw PlaybackSourceException(PlaybackSourceException.Reason.INVALID_RESPONSE)
            }
            PlaybackModels.model(data, id) ?: throw PlaybackSourceException(PlaybackSourceException.Reason.NO_PLAYABLE_SOURCE)
        }
    }

    /** Negotiate only on the exact model-provided VOD URL, without forwarding model/account headers. */
    internal fun compatibleModel(model: JSONObject, http: OkHttpClient, deadlineNanos: Long? = null): JSONObject {
        if (PlaybackModels.renditions(model).isNotEmpty()) return model
        // URL-only legacy models retain ContentRepository's original authorized-URL recovery.
        if (!model.has("video_list")) return model
        val endpoint = PlaybackModels.fallback(model) ?: return model
        val transport = anonymousHttp(http)
        var last: JSONObject? = null
        for (codec in listOf("1", "3")) {
            RequestScope.ensureActive()
            val url = endpoint.toHttpUrl().newBuilder().setQueryParameter("codec_type", codec).build()
            val request = Request.Builder().url(url).header("Accept", "application/json").get().build()
            val call = transport.newCall(request)
            deadlineNanos?.let {
                if (System.nanoTime() >= it) throw InterruptedIOException("deadline reached")
                call.timeout().deadlineNanoTime(it)
            }
            val candidate = RequestScope.execute(call) { response ->
                if (!response.isSuccessful) throw PlaybackSourceException(PlaybackSourceException.Reason.HTTP_REJECTED, response.code)
                val root = try { JSONObject(boundedText(response, 2 * 1024 * 1024L)) } catch (_: org.json.JSONException) {
                    throw PlaybackSourceException(PlaybackSourceException.Reason.INVALID_RESPONSE)
                }
                PlaybackModels.checkStatus(root)
                root.optJSONObject("video_info")?.optJSONObject("data")
                    ?: throw PlaybackSourceException(PlaybackSourceException.Reason.INVALID_RESPONSE)
            }
            if (PlaybackModels.renditions(candidate).isNotEmpty()) return candidate
            last = candidate
        }
        // Preserve the existing bounded auto-skip behavior for an explicitly unsupported video codec.
        val rows = last?.optJSONObject("video_list")
        val seed = last?.optString("key_seed").orEmpty()
        if (rows != null && rows.length() > 0 && rows.keys().asSequence().all { key ->
            val row = rows.optJSONObject(key)
            row != null && row.optString("codec_type").lowercase() in setOf("bytevc2", "bvc2") && runCatching {
                val raw = cleanUrl(row.optString("main_url"))
                val url = (if (seed.isBlank()) raw else MediaCrypto.decryptUrl(raw, decode64(seed))).toHttpUrlOrNull()
                url != null && url.username.isEmpty() && url.password.isEmpty()
            }.getOrDefault(false)
        }) throw IncompatibleStreamException()
        throw PlaybackSourceException(PlaybackSourceException.Reason.NO_PLAYABLE_SOURCE)
    }

    /** Existing-identity decoder recovery; metadata only ends negotiation, never filters returned tiers. */
    fun decoderFallbackLadder(id: String, device: Map<String, String>, http: OkHttpClient,
        signer: MobilePlaybackSigner, now: Long, acceptable: (Rendition) -> Boolean): StreamLadder? {
        require(id.matches(Regex("[0-9]{1,30}")))
        val budget = Budget(http, 3000)
        val model = videoTabModel(id, device, budget.http(), signer, now)
        val direct = PlaybackModels.renditions(model)
        val candidates = mutableListOf<Rendition>()
        val endpoint = PlaybackModels.fallback(model)
        if (endpoint != null) {
            for (codec in listOf("1", "3")) {
                RequestScope.ensureActive()
                val url = endpoint.toHttpUrl().newBuilder().setQueryParameter("codec_type", codec).build()
                val request = Request.Builder().url(url).header("Accept", "application/json").get().build()
                val rows = try { RequestScope.execute(anonymousHttp(budget.http()).newCall(request)) { response ->
                    if (!response.isSuccessful) throw PlaybackSourceException(PlaybackSourceException.Reason.HTTP_REJECTED, response.code)
                    val root = try { JSONObject(boundedText(response, 2 * 1024 * 1024L)) } catch (_: org.json.JSONException) {
                        throw PlaybackSourceException(PlaybackSourceException.Reason.INVALID_RESPONSE)
                    }
                    PlaybackModels.checkStatus(root)
                    val data = root.optJSONObject("video_info")?.optJSONObject("data")
                        ?: throw PlaybackSourceException(PlaybackSourceException.Reason.INVALID_RESPONSE)
                    PlaybackModels.renditions(data)
                } } catch (failure: IOException) {
                    rethrowCancellation(failure)
                    if (candidates.isEmpty() && direct.isEmpty()) throw failure
                    // Metadata can overstate codec dimensions. Keep valid URLs for the App's
                    // actual-track check even when the capability estimate rejects every row.
                    break
                }
                candidates += rows
                if (rows.any(acceptable)) break
            }
        }
        RequestScope.ensureActive()
        val rows = (candidates + direct).distinctBy { it.url }
        return rows.takeIf { it.isNotEmpty() }?.let(::StreamLadder)
    }

    /** Optional quality metadata only: one same-identity tab request, no codec/session recovery. */
    fun preferredQuality(id: String, device: Map<String, String>, http: OkHttpClient,
        signer: MobilePlaybackSigner, now: Long, quality: Int): List<Rendition> {
        val budget = Budget(http, 1200)
        return try {
            val model = videoTabModel(id, device, budget.http(), signer, now)
            RequestScope.ensureActive()
            PlaybackModels.renditions(model).filter { it.quality == quality }
        } catch (failure: IOException) {
            rethrowCancellation(failure)
            emptyList()
        }
    }

    fun ladder(id: String, device: Map<String, String>, http: OkHttpClient,
               signer: MobilePlaybackSigner, now: Long): StreamLadder = ladder(model(id, device, http, signer, now))

    fun ladder(model: JSONObject): StreamLadder {
        val rows = PlaybackModels.renditions(model)
        if (rows.isEmpty()) throw PlaybackSourceException(PlaybackSourceException.Reason.NO_PLAYABLE_SOURCE)
        return StreamLadder(rows)
    }

    internal fun boundedText(response: Response, limit: Long): String {
        val body = response.body ?: throw PlaybackSourceException(PlaybackSourceException.Reason.INVALID_RESPONSE)
        if (body.contentLength() > limit) throw IOException("播放信息过大")
        val source = body.source()
        source.request(limit + 1)
        RequestScope.ensureActive()
        if (source.buffer.size > limit) throw IOException("播放信息过大")
        return source.readUtf8()
    }
}
