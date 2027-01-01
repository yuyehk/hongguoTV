// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

// 内容数据访问入口：封装搜索、详情与播放信息请求；界面层通过此处获取内容数据。

import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** 站点 CDN 在重定向时下发 ttwid 并拦截无 Cookie 的后续请求，内存 Cookie 罐使其自动流转。 */
internal class MemoryCookies : CookieJar {
    private val store = ConcurrentHashMap<String, MutableList<Cookie>>()

    // RFC 语义：同名 + 同域 + 同路径的新 Cookie 替换旧值，而不是叠加。
    private fun List<Cookie>.replacedBy(cookies: List<Cookie>) =
        filter { kept -> cookies.none { it.name == kept.name && it.domain == kept.domain && it.path == kept.path } }
            .toMutableList()
            .also { it += cookies }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        store.compute(url.host) { _, kept -> kept.orEmpty().replacedBy(cookies) }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        return store[url.host].orEmpty().filter { it.expiresAt > now }
    }
}

internal fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }

internal fun JSONObject.str(key: String) = if (isNull(key)) "" else optString(key, "").trim()

internal fun cleanUrl(s: String) =
    s.replace("\\/", "/")
        .replace("\\u002F", "/", ignoreCase = true)
        .replace("\\u0026", "&")
        .replace("&amp;", "&")

internal class MissingRouterDataException : IOException("页面没有内容数据")
private class EmptyContentResponseException : IOException("内容接口返回空响应，请稍后重试")

data class Series(
    val id: String,
    val title: String,
    val cover: String = "",
    val description: String = "",
    val badge: String = "",
    val tags: String = "",
) {
    fun toJson() =
        JSONObject()
            .put("id", id)
            .put("title", title)
            .put("cover", cover)
            .put("description", description)
            .put("badge", badge)
            .put("tags", tags)

    companion object {
        fun fromJson(o: JSONObject) =
            Series(
                o.str("id"),
                o.str("title"),
                o.str("cover"),
                o.str("description"),
                o.str("badge"),
                o.str("tags"),
            )
    }
}

data class Detail(val series: Series, val episodes: List<String>)

data class RankPosition(val rank: Int?, val heat: String, val metrics: String = "")

data class ComicRanking(
    val positions: Map<String, RankPosition>,
    val totalPages: Int,
    val updatedText: String,
)

data class TrialHint(val episodeId: String, val episodeCount: Int)

data class CatalogPage(
    val items: List<Series>,
    val hasMore: Boolean,
    val ranking: ComicRanking? = null,
    val discovery: DiscoveryInfo? = null,
    val trialHints: Map<String, TrialHint> = emptyMap(),
)

data class StreamInfo(val url: String, val key: ByteArray?, val quality: String)

/** One playable rendition; width/height are the coded dimensions when the API reports them. */
data class Rendition(
    val quality: Int,
    val codec: String,
    val width: Int?,
    val height: Int?,
    val url: String,
    val key: ByteArray?,
) {
    fun toStreamInfo() = StreamInfo(url, key, if (quality > 0) "${quality}P" else "自动")
}

/**
 * All playable renditions of one episode. Capability-first selection: TV boxes commonly cap AVC
 * decoders at 1920x1088 with width/height checked independently, rejecting portrait sizes.
 */
class StreamLadder(val renditions: List<Rendition>, val qualityUpgrades: List<Rendition> = emptyList()) {
    // Ascending order: a greater element is the better tier (higher quality, h264 over others).
    // maxWithOrNull picks the best tier; minWithOrNull yields the closest-below fallback.
    private val better =
        compareBy<Rendition> { it.quality }.thenBy { if (it.codec in AVC_LABELS) 1 else 0 }

    fun select(maxQuality: Int, supported: (Rendition) -> Boolean = { true }): Rendition? {
        val pool = renditions.filter(supported).ifEmpty { renditions }
        return pool.filter { it.quality in 1..maxQuality }.maxWithOrNull(better)
            ?: pool.filter { it.quality <= 0 }.maxWithOrNull(better)
            ?: pool.minWithOrNull(better)
    }

    /** select() first, then every lower or equal tier best-first for verified downgrade. */
    fun playbackOrder(
        maxQuality: Int,
        supported: (Rendition) -> Boolean = { true },
    ): List<Rendition> {
        val pick = select(maxQuality, supported) ?: return emptyList()
        val alternates =
            renditions
                .filter { it !== pick && it.quality <= pick.quality }
                .sortedWith(better.reversed())
        return listOf(pick) + alternates
    }

    companion object {
        private val AVC_LABELS = setOf("h264", "avc", "avc1", "avc3")
    }
}

class ContentHttpException(val statusCode: Int) : IOException("内容请求失败（HTTP $statusCode）")

/** Only identified incompatible video codecs qualify for an optional episode skip. */
class IncompatibleStreamException : IOException("没有电视可播放的清晰度，请稍后再试或选择其他剧集")

class SearchSessionExpiredException : IOException("搜索结果已过期，请从第 1 页重新搜索")

class ContentRepository(
    val http: OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .cookieJar(MemoryCookies())
            .buildForApp(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val signer = Signer()
    private val playbackSession = PlaybackSession(http, clock)
    private val sdkPlaybackSession by lazy { MobileSdkPlaybackSession(http, clock) }
    @Volatile private var sdkPlaybackPreferred = false

    // 榜单页偶发被 CDN 软拦截（空响应或挂起到超时）：收紧超时并单次重试，
    // 让整榜失败在最坏约 15 秒内暴露，而不是分钟级的全局超时。
    private val rankHttp: OkHttpClient by lazy {
        http.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }
    private val site = "https://hongguoduanju.com"
    // Page metadata must not spend the whole loading budget before the directory can run.
    private val catalogHttp by lazy {
        http.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }
    private val homeCursors = mutableMapOf<ContentType, MutableMap<Int, DiscoveryCursor>>()
    private val suggestionWebId = UUID.randomUUID().toString()
    private data class SearchCursor(
        val searchId: String,
        val passback: String,
        val offset: Int?,
        val updatedAt: Long,
        val hasMore: Boolean,
        val identity: SearchSession.Profile,
    )

    private val searchCursors = linkedMapOf<Triple<ContentType, String, Int>, SearchCursor>()
    private val searchSession by lazy { SearchSession(http, clock) }
    private val appSearchRoutes = linkedSetOf<Pair<ContentType?, String>>()
    private val webSearchQueries=linkedMapOf<Pair<ContentType,String>,Long>()
    @Volatile private var appSearchRetryAt=0L

    // 构造并执行内容请求，统一检查 HTTP 状态和响应大小；仅按规则重试临时故障。
    private fun text(
        url: String,
        signed: Signer.Request? = null,
        retryTransient: Boolean = false,
        client: OkHttpClient = http,
    ): String {
        val request =
            Request.Builder()
                .url(url)
                .header("User-Agent", VendorConstants.VIDEO_UA)
                .header("Accept-Language", "zh-CN,zh;q=0.9")
        signed?.headers?.forEach { (k, v) -> request.header(k, v) }
        signed?.body?.let {
            request.post(it.toRequestBody("application/json; charset=utf-8".toMediaType()))
        }
        fun fetch() =
            RequestScope.execute(client.newCall(request.build())) { response ->
                if (!response.isSuccessful) throw ContentHttpException(response.code)
                val body = response.body ?: throw IOException("内容响应为空")
                if (body.contentLength() > 16 * 1024 * 1024) throw IOException("内容响应过大")
                val input = body.byteStream()
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (out.size() <= 16 * 1024 * 1024) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                }
                val bytes = out.toByteArray()
                if (bytes.size > 16 * 1024 * 1024) throw IOException("内容响应过大")
                if (bytes.isEmpty()) throw EmptyContentResponseException()
                String(bytes, Charsets.UTF_8)
            }
        try {
            return fetch()
        } catch (e: IOException) {
            val temporary =
                e is java.net.SocketTimeoutException ||
                    e is java.net.SocketException ||
                    e is java.net.UnknownHostException ||
                    (e is ContentHttpException && e.statusCode in setOf(500, 502, 503, 504))
            if (!retryTransient || !temporary || Thread.currentThread().isInterrupted) throw e
            // One bounded retry of the same read-only search page; navigation still cancels its
            // scope.
            try {
                Thread.sleep(700)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw java.io.InterruptedIOException("请求已取消")
            }
            return fetch()
        }
    }

    private fun router(url: String, client: OkHttpClient = http) =
        extractRouter(text(url, client = client)).optJSONObject("loaderData") ?: throw MissingRouterDataException()

    private fun checkCatalogCancellation(problem: IOException) {
        RequestScope.ensureActive()
        // OkHttp reports its whole-call deadline as InterruptedIOException("timeout").
        if (problem !is java.io.InterruptedIOException || problem.message != "timeout")
            rethrowCancellation(problem)
    }

    private fun canRecoverCatalog(problem: IOException): Boolean {
        checkCatalogCancellation(problem)
        return when (problem) {
            is ContentHttpException -> problem.statusCode in setOf(408, 444, 500, 502, 503, 504)
            is EmptyContentResponseException, is MissingRouterDataException,
            is java.io.InterruptedIOException, is java.net.SocketException,
            is java.io.EOFException, is java.net.UnknownHostException -> true
            else -> false
        }
    }

    private fun card(item: JSONObject): Series {
        val o = item.optJSONObject("video_data") ?: item
        val count =
            o.optInt(
                "episode_cnt",
                o.optJSONObject("series_episode_info")?.optInt("episode_cnt", 0) ?: 0,
            )
        val tags = o.optJSONArray("tags") ?: o.optJSONArray("category_list") ?: JSONArray()
        return Series(
            o.str("series_id"),
            o.str("series_name").ifEmpty { o.str("series_title").ifEmpty { item.str("name") } },
            cleanUrl(o.str("series_cover")),
            o.str("series_intro"),
            o.str("episode_right_text").ifEmpty { if (count > 0) "全 ${count} 集" else "" },
            (0 until minOf(tags.length(), 5)).joinToString(" · ") {
                tags.optJSONObject(it)?.str("name") ?: tags.optString(it)
            },
        )
    }

    private fun valid(rows: List<Series>) =
        rows
            .filter { it.id.matches(Regex("[0-9]{1,30}")) && it.title.isNotBlank() }
            .distinctBy { it.id }

    fun comicRanking(page: Int = 1): CatalogPage {
        require(page in 1..100)
        return ComicRank.parse(text("$site/rank/hot-comic-drama?page=$page"), page)
    }

    fun rankPage(board: RankBoard, page: Int = 1): CatalogPage {
        require(page in 1..100)
        // 榜单走收紧超时的专用客户端并重试一次瞬时失败；ttwid 由内存 Cookie 罐自动携带。
        val body =
            text(
                "$site/rank/${board.route}?page=$page",
                retryTransient = true,
                client = rankHttp,
            )
        return ComicRank.parse(body, page, board)
    }

    fun rankSnapshot(board: RankBoard): RankSnapshot {
        val first = rankPage(board)
        val meta = first.ranking ?: throw IOException("榜单信息缺失")
        // Public boards currently expose 100 entries across five pages. Never claim
        // a complete board if the upstream size changes beyond this bounded request.
        if (meta.totalPages > 5) throw IOException("榜单页数已变化，请稍后重试")
        val rows = first.items.toMutableList()
        val positions = meta.positions.toMutableMap()
        for (page in 2..meta.totalPages) {
            val next = rankPage(board, page)
            if (next.ranking?.totalPages != meta.totalPages) throw IOException("榜单正在更新，请刷新重试")
            rows += next.items
            positions.putAll(next.ranking.positions)
        }
        return RankSnapshot(board, rows.distinctBy { it.id }, meta.copy(positions = positions))
    }

    fun home(page: Int = 1, type: ContentType = ContentType.SHORT): CatalogPage {
        require(page in 1..100)
        val cursor = synchronized(homeCursors) { homeCursors[type]?.get(page) }
        if (cursor != null) return discoveryHome(type, cursor)
        val result = try {
            webHome(page, type)
        } catch (problem: IOException) {
            if (page != 1 || !canRecoverCatalog(problem)) throw problem
            return discoveryHome(type, null)
        }
        if (page == 1) {
            RequestScope.ensureActive()
            if (result.items.isEmpty()) return discoveryHome(type, null)
            synchronized(homeCursors) { homeCursors.remove(type) }
        }
        return result
    }

    private fun webHome(page: Int, type: ContentType): CatalogPage {
        if (type == ContentType.COMIC)
            return ComicRank.parse(text("$site/rank/hot-comic-drama?page=$page", client = catalogHttp), page)
        val data = router("$site/category?tab=1&sort_type=1" + if (page > 1) "&page=$page" else "", catalogHttp)
        val section =
            data.optJSONObject("category_page")
                ?: data.optJSONObject("category_$")
                ?: throw MissingRouterDataException()
        val rows =
            section.optJSONArray("recommendList")
                ?: section.optJSONObject("categoryData")?.optJSONArray("recommendList")
                ?: throw MissingRouterDataException()
        val items = valid(rows.objects().map(::card))
        val lastPage = section.optJSONObject("pagination")?.optInt("totalPages", 100) ?: 100
        return CatalogPage(items, items.isNotEmpty() && page < minOf(lastPage, 100))
    }

    private fun discoveryHome(type: ContentType, cursor: DiscoveryCursor?): CatalogPage {
        RequestScope.ensureActive()
        val genre = if (type == ContentType.COMIC) "comic_series" else "short_play"
        val result = fetchDiscovery(DiscoverySelection(mapOf("genre" to genre)), cursor, forHome = true)
        RequestScope.ensureActive()
        if (result.items.isEmpty()) throw IOException("分类暂无可用剧集")
        synchronized(homeCursors) {
            val pages = homeCursors.getOrPut(type) { mutableMapOf() }
            if (cursor == null) pages.clear()
            else if (pages[cursor.page] != cursor) throw IOException("首页已刷新，请重新选择")
            pages.keys.removeAll { it > (cursor?.page ?: 1) }
            result.next?.let { pages[it.page] = it }
        }
        return CatalogPage(result.items, result.next != null)
    }

    fun filteredDiscovery(
        selection: DiscoverySelection,
        cursor: DiscoveryCursor? = null,
    ): FilteredDiscoveryPage = fetchDiscovery(selection, cursor, forHome = false)

    private fun fetchDiscovery(
        selection: DiscoverySelection,
        cursor: DiscoveryCursor?,
        forHome: Boolean,
    ): FilteredDiscoveryPage {
        val values = VendorConstants.device.toMutableMap()
        for (key in
            listOf(
                "version_code",
                "manifest_version_code",
                "update_version_code",
                "pv_player",
            )) values[key] = "73532"
        values["version_name"] = "7.3.5.32"
        val signed =
            signer.sign(
                "https://api5-normal-sinfonlineb.fqnovel.com/reading/distribution/category/landpage/v/",
                values,
                selection.request(cursor).toString().toByteArray(Charsets.UTF_8),
            )
        return FilteredDiscoveryParser.parse(
            text(signed.url, signed, retryTransient = !forHome, client = if (forHome) catalogHttp else http),
            cursor,
        )
    }

    fun discover(category: DramaCategory, topic: String = "", page: Int = 1): CatalogPage {
        require(
            page in 1..100 && (topic.isEmpty() || topic.matches(Regex("[a-z0-9]+(?:-[a-z0-9]+)*")))
        )
        val path = "/category/${category.route}" + if (topic.isBlank()) "" else "/$topic"
        val data = router("$site$path?page=$page")
        val section =
            data.optJSONObject("category_$")
                ?: data.optJSONObject("category_page")
                ?: throw IOException("分类找剧数据已变化")
        val info = DiscoveryParser.info(section, category, topic, page)
        val rows = section.optJSONArray("recommendList") ?: throw IOException("分类剧集列表缺失")
        val items = valid(rows.objects().map(::card))
        if (rows.length() > 0 && items.isEmpty()) throw IOException("分类剧集格式已变化")
        return CatalogPage(items, items.isNotEmpty() && page < info.totalPages, discovery = info)
    }

    // 按内容类型执行关键词搜索；分页状态由对应的搜索实现维护。
    fun search(keyword: String, page: Int = 1, type: ContentType = ContentType.SHORT): CatalogPage {
        require(keyword.isNotBlank() && keyword.length<=80 && page in 1..100)
        RequestScope.ensureActive()
        val key=type to keyword
        if (synchronized(appSearchRoutes) { key in appSearchRoutes })
            return appSearchAll(keyword, page, type)
        val useWebsite=synchronized(webSearchQueries) {
            webSearchQueries.entries.removeAll { clock()-it.value>600_000 }
            if(page==1) webSearchQueries.remove(key)
            key in webSearchQueries
        }
        if(page>1 && !useWebsite) {
            val previous=synchronized(searchCursors) { searchCursors[Triple(type,keyword,page-1)] }
            if(previous==null || clock()-previous.updatedAt>300_000 || clock()<appSearchRetryAt)
                throw SearchSessionExpiredException()
        }
        if(!useWebsite && clock()>=appSearchRetryAt) {
            try {
                val result=appSearch(keyword,page,type)
                if(result.items.isNotEmpty() || !result.hasMore) return result
            } catch(e: Exception) {
                rethrowCancellation(e)
                if(e is SearchSessionExpiredException) throw e
                // An empty/rejected App response is not a network outage. Avoid repeating it per query.
                appSearchRetryAt=clock()+300_000
                if(page>1) throw SearchSessionExpiredException()
            }
        }
        if(page>1 && !useWebsite) {
            appSearchRetryAt=clock()+300_000
            throw SearchSessionExpiredException()
        }
        val result=webSearch(keyword,page,type)
        synchronized(webSearchQueries) {
            webSearchQueries[key]=clock()
            while(webSearchQueries.size>100) webSearchQueries.remove(webSearchQueries.keys.first())
        }
        return result
    }
    private val webSearchHttp by lazy {
        searchSession.transport.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS).build()
    }

    // Only website-first searches have an unused App route. A typed search may already
    // have tried the App. Do not bounce between sources or spend two timeouts on one host.
    private fun searchPageBody(url: String, recoverTransport: Boolean): String? {
        val client = if (recoverTransport) webSearchHttp else searchSession.transport
        val body = try {
            try {
                text(url, client = client)
            } catch (error: ContentHttpException) {
                if (error.statusCode !in 502..504 && !(recoverTransport && error.statusCode == 500)) throw error
                RequestScope.ensureActive()
                text(url, client = client)
            }
        } catch (error: IOException) {
            RequestScope.ensureActive()
            if (error is ContentHttpException && error.statusCode in setOf(403, 444)) return null
            if (recoverTransport && canRecoverCatalog(error)) return null
            throw error
        }
        RequestScope.ensureActive()
        return body.removePrefix("\uFEFF").takeUnless { it.trimStart().startsWith("<") }
    }

    private fun recoverWebsiteSearch(keyword: String, page: Int, type: ContentType?): CatalogPage {
        rememberAppSearchRoute(type to keyword)
        if (page > 1) throw SearchSessionExpiredException()
        return appSearchAll(keyword, page, type)
    }

    private fun websiteSearchItems(rows: JSONArray, type: ContentType?): List<Series> {
        val genre = when (type) {
            ContentType.COMIC -> "205"
            ContentType.SHORT -> "203"
            null -> null
        }
        return valid(rows.objects().flatMap { row ->
            val videos = row.optJSONArray("video_data")?.objects()
                ?: listOf(row.optJSONObject("video_data") ?: row)
            videos.filter { video ->
                SearchPayload.playable(video) &&
                    (genre == null || video.str("genre").ifBlank { row.str("genre") } == genre)
            }.map { video ->
                card(video).copy(title = SearchPayload.title(video) { row.str("name") })
            }
        })
    }

    private fun webSearch(keyword: String,page: Int,type: ContentType): CatalogPage {
        val url="$site/api/search/result/?query=${Signer.encode(keyword)}&page=$page"
        val body = searchPageBody(url, recoverTransport = false)
            ?: return recoverWebsiteSearch(keyword, page, type)
        val data=try { JSONObject(body) } catch(e: org.json.JSONException) { throw IOException("搜索数据格式异常，请稍后重试",e) }
        val rows=data.optJSONArray("searchList") ?: throw IOException("搜索数据结构已变化")
        if(data.optInt("pageNum",page)!=page) throw IOException("搜索分页信息异常，请重新搜索")
        val items = websiteSearchItems(rows, type)
        val lastPage=data.optInt("totalPages",page)
        // A genre-filtered page can be empty while subsequent source pages still contain matches.
        return CatalogPage(items,data.optBoolean("hasMore",false) && page<minOf(lastPage,100))
    }
    private fun appSearch(keyword: String, page: Int, type: ContentType): CatalogPage {
        RequestScope.ensureActive()
        // A typed request or page turn advances only some cursors. Invalidate the combined
        // snapshot first, even if a request fails halfway through the two categories.
        firstPages.remove(keyword)
        val identity = searchSession.profile()
        val cursor=synchronized(searchCursors) {
            val now=clock()
            searchCursors.entries.removeAll { now-it.value.updatedAt !in 0..300000 ||
                it.value.identity !== identity || (page==1 && it.key.first==type && it.key.second==keyword) }
            searchCursors[Triple(type,keyword,page-1)]
        }
        if(page>1 && cursor==null) throw SearchSessionExpiredException()
        if (cursor != null && !cursor.hasMore) {
            rememberSearchCursor(type, keyword, page, cursor.copy(updatedAt = clock()))
            return CatalogPage(emptyList(), false)
        }
        val values = identity.values.toMutableMap()
        values.putAll(linkedMapOf("query" to keyword,"count" to "20",
            "offset" to (cursor?.offset ?: ((page-1)*20)).toString(),"tab_type" to type.searchTab.toString(),
            "bookshelf_search_plan" to "4","use_correct" to "true","user_is_login" to "0"))
        cursor?.let {
            if(it.searchId.isNotBlank()) values["search_id"]=it.searchId
            if(it.passback.isNotBlank()) values["passback"]=it.passback
        }
        val signed=identity.signer.sign("https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/tab/v",values)
        val result = try {
            SearchPayload.parse(searchSession.fetch(signed, identity), type, keyword)
        } catch (missing: SearchTabMissingException) {
            // Mark just this tab exhausted. The other tab keeps its own continuation cursor.
            rememberSearchCursor(type, keyword, page, SearchCursor("", "", null, clock(), false, identity))
            throw missing
        }
        rememberSearchCursor(type, keyword, page, SearchCursor(result.searchId, result.passback,
            result.nextOffset, clock(), result.hasMore, identity))
        return CatalogPage(result.items, result.hasMore && page < 100)
    }

    private fun rememberSearchCursor(type: ContentType, keyword: String, page: Int, cursor: SearchCursor) {
        synchronized(searchCursors) {
            RequestScope.ensureActive()
            searchCursors[Triple(type,keyword,page)] = cursor
            while(searchCursors.size>100) searchCursors.remove(searchCursors.keys.first())
        }
    }

    private data class FirstPage(val page: CatalogPage, val fromApp: Boolean)
    private val firstPages = SearchCache<FirstPage>(clock, 16)
    private val suggestions = SearchCache<List<String>>(clock, 32)

    /** Anonymous first-party website suggestions; pinyin matching is provided by the server. */
    fun searchSuggestions(keyword: String): List<String> {
        val clean = keyword.trim()
        if (clean.isEmpty()) return emptyList()
        require(clean.length <= 80)
        suggestions.get(clean)?.let { return it }
        val raw =
            text(
                "$site/incent_resource/suggestion?app_id=8662&web_id=$suggestionWebId&query=${Signer.encode(clean)}&count=8"
            )
        val rows = JSONObject(raw).optJSONArray("suggest_list") ?: throw IOException("搜索联想暂不可用")
        return rows
            .objects()
            .map {
                it.str("name").ifBlank {
                    it.optJSONArray("display_words")?.optString(0).orEmpty().trim()
                }
            }
            .filter { it.isNotBlank() && it.length <= 80 }
            .distinct()
            .take(8)
            .also { if (it.isNotEmpty()) suggestions.put(clean, it) }
    }

    fun searchAll(keyword: String, page: Int = 1, type: ContentType? = null): CatalogPage {
        if (type != null) return searchAllPage(keyword, page, type = type)
        val primary = searchPrimary(keyword, page)
        return if (page == 1) expandSearch(keyword, primary) else primary
    }

    private fun hasFirstCursors(keyword: String): Boolean = synchronized(searchCursors) {
        val now = clock()
        ContentType.entries.all { type ->
            val cursor = searchCursors[Triple(type, keyword, 1)]
            cursor != null && now - cursor.updatedAt in 0L..300_000L
        } && searchCursors.keys.none { it.second == keyword && it.third > 1 }
    }

    /** A warm App page is valid only while both category cursors still belong to page one. */
    fun searchPrimary(keyword: String, page: Int = 1, refresh: Boolean = false): CatalogPage {
        RequestScope.ensureActive()
        if (page != 1) return searchAllPage(keyword, page)
        val route = null to keyword
        if (refresh) firstPages.remove(keyword)
        val hit = firstPages.get(keyword)
        val fromApp = synchronized(appSearchRoutes) { route in appSearchRoutes }
        if (hit != null && hit.fromApp == fromApp && (!fromApp || hasFirstCursors(keyword)))
            return hit.page
        val primary = searchAllPage(keyword, page)
        val usedApp = synchronized(appSearchRoutes) { route in appSearchRoutes }
        if (primary.items.isNotEmpty() && (!usedApp || hasFirstCursors(keyword)))
            firstPages.put(keyword, FirstPage(primary, usedApp))
        return primary
    }

    /** Optional related-work lookups are separate so the UI can paint primary results first. */
    fun expandSearch(keyword: String, primary: CatalogPage): CatalogPage {
        RequestScope.ensureActive()
        if (primary.items.isEmpty()) return primary
        val family = SeasonContinuation.baseTitle(keyword)
        if (family.length < 2) return primary
        val requested = SeasonContinuation.season(keyword)
        val seed = primary.items.firstOrNull {
            SeasonContinuation.baseTitle(it.title) == family &&
                (requested != null || SeasonContinuation.season(it.title, it.badge, it.tags) != null)
        } ?: return primary
        val related = try {
            loadRelated(seed.id, force = false, forSearch = true)
        } catch (error: IOException) {
            checkCatalogCancellation(error)
            return primary
        }
        RequestScope.ensureActive()
        val extra = related.filter {
            it.confirmed && !it.upcoming && SeasonContinuation.baseTitle(it.series.title) == family &&
                SeasonContinuation.season(it.series.title, it.season) != null
        }.map {
            if (SeasonContinuation.season(it.series.title) != null) it.series
            else it.series.copy(badge = it.season + " · " + it.series.badge)
        }
        if (extra.isEmpty()) return primary
        return primary.copy(items = SearchPayload.prioritize((primary.items + extra).distinctBy { it.id }, keyword))
    }

    private fun searchAllPage(keyword: String, page: Int, preserveMore: Boolean = false,
                              type: ContentType? = null): CatalogPage {
        require(keyword.isNotBlank() && keyword.length <= 80 && page in 1..100)
        RequestScope.ensureActive()
        val route = type to keyword
        if (synchronized(appSearchRoutes) { route in appSearchRoutes })
            return appSearchAll(keyword, page, type)
        val raw = searchPageBody("$site/api/search/result?query=${Signer.encode(keyword)}&page=$page", recoverTransport = true)
            ?: return recoverWebsiteSearch(keyword, page, type)
        val section =
            try {
                JSONObject(raw)
            } catch (_: Exception) {
                throw IOException("搜索响应格式已变化，请稍后重试")
            }
        if (section.has("pageNum") && section.optInt("pageNum") != page)
            throw IOException("搜索页码不匹配，请重新搜索")
        val rows = section.optJSONArray("searchList") ?: throw IOException("搜索数据结构已变化")
        val items = SearchPayload.prioritize(websiteSearchItems(rows, type), keyword)
        val more =
            when {
                section.has("hasMore") -> section.optBoolean("hasMore")
                section.optInt("totalPages") > 0 -> page < section.optInt("totalPages")
                else -> preserveMore || page < 100
            }
        return CatalogPage(items, if (preserveMore) more else rows.length() > 0 && page < 100 && more)
    }

    private fun rememberAppSearchRoute(route: Pair<ContentType?, String>) {
        synchronized(appSearchRoutes) {
            RequestScope.ensureActive()
            if (route.first == null) firstPages.remove(route.second)
            appSearchRoutes.add(route)
            while (appSearchRoutes.size > 100) appSearchRoutes.remove(appSearchRoutes.first())
        }
    }

    private fun appSearchAll(keyword: String, page: Int, type: ContentType?): CatalogPage {
        val types = type?.let { listOf(it) } ?: ContentType.entries
        val pages = types.mapNotNull { category ->
            RequestScope.ensureActive()
            try {
                appSearch(keyword, page, category)
            } catch (missing: SearchTabMissingException) {
                if (type != null) throw missing
                null
            } catch (error: ContentHttpException) {
                throw SearchUnavailableException("备用搜索请求失败（HTTP ${error.statusCode}）", error)
            }
        }
        if (pages.isEmpty()) throw SearchUnavailableException("搜索服务未提供短剧或漫剧，请稍后重试")
        return CatalogPage(SearchPayload.prioritize(pages.flatMap { it.items }.distinctBy { it.id }, keyword),
            pages.any { it.hasMore })
    }

    private val relatedCache = linkedMapOf<String, List<RelatedWork>>()

    private data class RelatedSearch(
        val official: List<RelatedWork>,
        val officialMissing: Boolean,
        val pages: MutableMap<Int, RelatedWorksPage> = linkedMapOf(),
        var updatedAt: Long,
    )
    private val relatedSearchCache = linkedMapOf<Pair<String, String>, RelatedSearch>()
    // Independent search state: opening a detail must never reset the catalog's live cursor.
    private val seasonSearch by lazy { ContentRepository(http, clock) }

    /** Snapshot only. A picker must never start network work on the UI thread. */
    fun cachedSeasons(current: Series, catalog: List<Series>): List<SeasonOption> {
        val rows = synchronized(relatedSearchCache) {
            relatedSearchCache[current.id to current.title]?.let { state ->
                state.pages.values.lastOrNull()?.items ?: state.official
            }
        } ?: synchronized(relatedCache) { relatedCache[current.id] }.orEmpty()
        return SeasonFamilies.playable(current, rows, catalog)
    }

    fun needsSeasonLookup(current: Series): Boolean =
        current.id.matches(Regex("[0-9]{1,30}")) &&
            synchronized(relatedCache) { current.id !in relatedCache }

    /** Direct playback can skip the detail screen. Only make the bounded, single-host lookup. */
    fun loadSeasons(current: Series, catalog: List<Series>): List<SeasonOption> {
        val official = loadRelated(current.id, force = false, forSearch = true)
        return SeasonFamilies.playable(current, official, catalog)
    }

    /** One explicit website search page per invocation, never invoked by favorite monitoring. */
    fun relatedComplete(current: Series, page: Int = 1, force: Boolean = false): RelatedWorksPage {
        require(current.id.matches(Regex("[0-9]{1,30}")) && page in 1..100)
        val key = current.id to current.title
        val query = SeasonFamilies.keyword(current)
        var state = synchronized(relatedSearchCache) {
            relatedSearchCache.entries.removeAll { clock() - it.value.updatedAt > 600_000 }
            if (force && page == 1) relatedSearchCache.remove(key)
            relatedSearchCache[key]
        }
        synchronized(relatedSearchCache) { state?.pages?.get(page) }?.let { return it }
        if (page > 1 && synchronized(relatedSearchCache) { state?.pages?.get(page - 1)?.nextPage } != page)
            throw SearchSessionExpiredException()
        if (state == null) {
            var officialMissing = false
            val official = try { related(current.id, force) } catch (failure: Exception) {
                rethrowCancellation(failure)
                officialMissing = true
                emptyList()
            }
            state = RelatedSearch(official, officialMissing, updatedAt = clock())
            synchronized(relatedSearchCache) {
                while (relatedSearchCache.size >= 8) relatedSearchCache.remove(relatedSearchCache.keys.first())
                relatedSearchCache[key] = state
            }
        }
        val active = state
        val before = synchronized(relatedSearchCache) { active.pages[page - 1]?.items } ?: active.official
        if (query.isBlank()) return RelatedWorksPage(before, null, false, "片名缺少可搜索的主体，仅显示官方相关作品")
        val searched = try { seasonSearch.searchAllPage(query, page, preserveMore = true) } catch (failure: Exception) {
            rethrowCancellation(failure)
            return RelatedWorksPage(before, page, false,
                (if (active.officialMissing) "官方相关作品未读取；" else "") + "同名搜索第${page}页未完成，可重试，当前列表不完整")
        }
        val items = SeasonFamilies.merge(current, before, searched.items)
        val more = searched.hasMore
        val complete = !more
        val message = (if (active.officialMissing) "官方相关作品未读取；" else "") + when {
            more && page < 100 -> "同名搜索已读第${page}页，仍有更多结果；搜索匹配需手动核对"
            more -> "同名搜索达到100页上限，列表可能不完整；搜索匹配需手动核对"
            else -> "同名搜索已读完，可能存在不同命名的续作；搜索匹配需手动核对"
        }
        val result = RelatedWorksPage(items, if (more && page < 100) page + 1 else null, complete, message)
        synchronized(relatedSearchCache) {
            active.pages[page] = result
            active.updatedAt = clock()
        }
        return result
    }

    private fun rethrowCancellation(failure: Exception) {
        if (Thread.currentThread().isInterrupted ||
            (failure is java.io.InterruptedIOException && failure !is java.net.SocketTimeoutException) ||
            failure is java.util.concurrent.CancellationException ||
            failure.message in setOf("Canceled", "请求已取消")) throw failure
    }

    fun related(id: String, force: Boolean = false): List<RelatedWork> =
        loadRelated(id, force, forSearch = false)

    private val seasonLookupHttp by lazy {
        http.newBuilder().callTimeout(1500, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false).followRedirects(false).build()
    }

    private fun loadRelated(id: String, force: Boolean, forSearch: Boolean): List<RelatedWork> {
        RequestScope.ensureActive()
        require(id.matches(Regex("[0-9]{1,30}")))
        if (!force)
            synchronized(relatedCache) {
                relatedCache[id]?.let {
                    return it
                }
            }
        var failure: Exception? = null
        val values =
            VendorConstants.device.toMutableMap().apply {
                for (key in
                    listOf(
                        "version_code",
                        "manifest_version_code",
                        "update_version_code",
                        "pv_player",
                    )) put(key, "72232")
                put("version_name", "7.2.2.32")
                putAll(
                    mapOf(
                        "scene" to "10",
                        "from" to "detail_page_more_related",
                        "book_id" to id,
                        "new_search_middle_page" to "false",
                        "bookstore_tab_type" to "0",
                        "query_history_removed" to "false",
                        "user_is_login" to "0",
                        "bookstore_tab" to "0",
                        "search_middle_page_version" to "0",
                        "pad_column_detail" to "0",
                        "hot_word_exchange" to "false",
                        "device_level" to "3",
                        "limit" to "0",
                        "offset" to "0",
                        "is_horizontal_screen" to "false",
                        "reader_single_col_from_ip_strategy" to "false",
                    )
                )
            }
        for (host in
            listOf(
                "api5-normal-sinfonlinec.fqnovel.com",
                "api5-normal-hl.fqnovel.com",
                "api5-normal-lf.fqnovel.com",
            ).take(if (forSearch) 1 else 3)) {
            try {
                val request = signer.sign("https://$host/reading/bookapi/plan/v:version/", values)
                val raw = text(request.url, request, client = if (forSearch) seasonLookupHttp else http)
                if (raw.isBlank()) {
                    failure = IOException("相关作品接口暂无响应")
                    continue
                }
                val rows = RelatedWorks.parse(raw, id)
                RequestScope.ensureActive()
                if (forSearch && rows.isEmpty()) return rows
                synchronized(relatedCache) {
                    if (relatedCache.size >= 8) relatedCache.remove(relatedCache.keys.first())
                    relatedCache[id] = rows
                }
                return rows
            } catch (problem: Exception) {
                rethrowCancellation(problem)
                failure = problem
            }
        }
        throw IOException("相关作品暂时无法加载，请重试", failure)
    }

    /** A catalog/history selection already identifies the series; the directory API is independent. */
    fun detail(series: Series): Detail = loadDetail(series.id, series.takeIf { it.title.isNotBlank() })

    fun detail(id: String): Detail = loadDetail(id, null)

    private fun loadDetail(id: String, selected: Series?): Detail {
        require(id.matches(Regex("[0-9]{1,30}")))
        // Only a failed metadata read may start recovery. Directory failures must not
        // enter this catch and repeat the same two requests.
        val metadata = try {
            router("$site/detail?series_id=$id", if (selected != null) catalogHttp else http)
                .optJSONObject("detail_page")
                ?.optJSONObject("seriesDetail") ?: throw MissingRouterDataException()
        } catch (problem: IOException) {
            if (selected == null || !canRecoverCatalog(problem)) throw problem
            null
        }
        RequestScope.ensureActive()
        val matching = metadata?.takeIf {
            val key = (it.optJSONObject("video_data") ?: it).str("series_id")
            key.isBlank() || key == id
        }
        val series = matching?.let { card(it).copy(id = id) }?.takeIf { it.title.isNotBlank() }
            ?: selected ?: throw IOException("剧集详情暂不可用")
        val expected = maxOf(
            matching?.let(EpisodeDirectory::expectedCount) ?: 0,
            selected?.let { EpisodeDirectory.badgeCount(it.badge) } ?: 0,
        )
        val episodes = matching?.let(EpisodeDirectory::fromWeb)?.takeIf { it.size >= expected }
            ?: directoryEpisodes(id, expected)
        RequestScope.ensureActive()
        return Detail(series, episodes)
    }

    private fun directoryEpisodes(id: String, expectedCount: Int): List<String> {
        // Two known hosts at most, each bounded by ten seconds; no playback registration
        // or account authentication, redirects, automatic retries, or shared cookie writes.
        val transport = http.newBuilder().cookieJar(CookieJar.NO_COOKIES)
            .authenticator(okhttp3.Authenticator.NONE).proxyAuthenticator(okhttp3.Authenticator.NONE)
            .cache(null).followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(5, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                val original = chain.request()
                val clean = original.newBuilder()
                original.headers.names().filter { it.lowercase() in setOf(
                    "cookie", "cookie2", "authorization", "proxy-authorization", "x-tt-token",
                    "x-ss-token", "x-tt-passport-csrf-token", "x-ss-cookie", "x-cookie",
                ) }.forEach(clean::removeHeader)
                chain.proceed(clean.build())
            }.build()
        val failures = mutableListOf<IOException>()
        for (host in listOf("api5-normal-sinfonlinea.fqnovel.com", "api5-normal-sinfonlineb.fqnovel.com")) {
            RequestScope.ensureActive()
            val request = signer.sign("https://$host/reading/bookapi/directory/all_items/v/",
                VendorConstants.device + mapOf("book_id" to id, "need_version" to "true"))
            try {
                val body = text(request.url, request, client = transport)
                RequestScope.ensureActive()
                return EpisodeDirectory.parse(body, expectedCount)
            } catch (problem: IOException) {
                checkCatalogCancellation(problem)
                failures += problem
            }
        }
        if (failures.isNotEmpty() && failures.all { it is EpisodeDirectoryUnavailableException })
            throw EpisodeDirectoryUnavailableException()
        throw IOException("完整分集暂不可用，请稍后重试", failures.lastOrNull()).also { error ->
            failures.dropLast(1).forEach(error::addSuppressed)
        }
    }

    fun stream(
        id: String,
        maxQuality: Int = 1080,
        supported: (Rendition) -> Boolean = { true },
    ): StreamInfo {
        val selected =
            streamLadder(id).select(maxQuality, supported)
                ?: throw IOException("没有电视可播放的清晰度，请稍后再试或选择其他剧集")
        val info = selected.toStreamInfo()
        return if (selected.quality > maxQuality) info.copy(quality = info.quality + "（兼容资源）")
        else info
    }

    /** Recover an empty direct model through our own anonymous SDK session, then reuse it. */
    private fun playbackModel(id: String, allowIdentityRecovery: Boolean, preferTab: Boolean): JSONObject {
        if (sdkPlaybackPreferred) return MobilePlayback.compatibleModel(sdkPlaybackSession.model(id, allowIdentityRecovery), http)
        return try {
            playbackSession.model(id, allowIdentityRecovery, preferTab)
        } catch (empty: EmptyPlaybackResponseException) {
            RequestScope.ensureActive()
            // Speculative preload may use an established SDK session, but cannot start a new recovery.
            if (!allowIdentityRecovery || !MobileSdkSigner.acceptsEpisodeId(id)) throw empty
            val model = sdkPlaybackSession.model(id, allowIdentityRecovery)
            // A valid SDK model selects the source even when this episode has no supported codec;
            // auto-skip must be able to fetch the following episode without re-entering legacy cooldown.
            sdkPlaybackPreferred = true
            MobilePlayback.compatibleModel(model, http)
        }
    }

    /** Anonymous playback protocols; retain legacy media parsing for older fallback models. */
    @JvmOverloads
    fun streamLadder(id: String, allowIdentityRecovery: Boolean = true, preferredQuality: Int? = null): StreamLadder {
        val preferTab = (preferredQuality ?: 0) >= 1080 && !sdkPlaybackPreferred
        val model = playbackModel(id, allowIdentityRecovery, preferTab)
        val current = PlaybackModels.renditions(model)
        if (current.isNotEmpty()) {
            val identity = playbackSession.existing()
            val upgrades = if (!preferTab && allowIdentityRecovery && preferredQuality != null && preferredQuality > 0 &&
                current.none { it.quality >= preferredQuality } && identity != null) {
                MobilePlayback.preferredQuality(id, identity, http, MobilePlayback.signer, clock(), preferredQuality)
                    .filter { row -> current.none { it.url == row.url } }
            } else emptyList()
            return StreamLadder(current, upgrades)
        }
        // The current model already carries plain media URLs, dimensions and CENC keys.
        // Only use the legacy fallback endpoint when this shape has no usable rendition.
        val fallback = PlaybackModels.fallback(model).orEmpty()
        if (!fallback.startsWith("https://")) {
            if (PlaybackModels.incompatibleInline(model)) throw IncompatibleStreamException()
            throw IOException("播放地址格式异常")
        }
        val info =
            JSONObject(text(fallback)).optJSONObject("video_info")?.optJSONObject("data")
                ?: throw IOException("没有播放资源")
        return try {
            legacyStreamLadder(info)
        } catch (unsupported: IncompatibleStreamException) {
            // Some models pin every definition to ByteVC2 file IDs even when compatible HEVC
            // encodes exist. Negotiate once on the supplied URL, preserving its authorization
            // and video identity. Ordinary/malformed/network responses never take this path.
            val url = fallback.toHttpUrl()
            if (url.queryParameter("force_fids").isNullOrBlank() ||
                url.queryParameter("codec_type") != "4") throw unsupported
            val compatible = url.newBuilder().removeAllQueryParameters("force_fids")
                .setQueryParameter("codec_type", "1").build()
            val alternate = JSONObject(text(compatible.toString())).optJSONObject("video_info")
                ?.optJSONObject("data") ?: throw IOException("没有播放资源")
            // Parse the alternate's own URLs/keys and validate codecs again; never recurse.
            legacyStreamLadder(alternate)
        }
    }

    /** One codec lookup after the player rejects the actual tracks; never starts an identity. */
    fun decoderFallbackLadder(id: String, acceptable: (Rendition) -> Boolean): StreamLadder? {
        require(id.matches(Regex("[0-9]{1,30}")))
        RequestScope.ensureActive()
        val identity = playbackSession.existing() ?: return null
        return MobilePlayback.decoderFallbackLadder(id, identity, http, MobilePlayback.signer, clock(), acceptable)
    }

    private fun legacyStreamLadder(info: JSONObject): StreamLadder {
        val videoList = info.optJSONObject("video_list") ?: throw IOException("没有可用清晰度")
        // ByteVC2 resources can expose playable audio but no video track in Android's MP4
        // extractor.
        // Keep missing legacy codec labels usable, but never select a known incompatible variant.
        val rawRows = videoList.keys().asSequence().mapNotNull { videoList.optJSONObject(it) }.toList()
        val rows =
            videoList
                .keys()
                .asSequence()
                .mapNotNull { k -> videoList.optJSONObject(k)?.let { k to it } }
                .filter {
                    it.second.str("main_url").isNotEmpty() &&
                        it.second.str("codec_type").lowercase() !in setOf("bytevc2", "bvc2")
                }
                .map { (k, o) ->
                    Triple(
                        qualityNumber(
                            o.str("quality_desc").ifEmpty {
                                o.str("height").ifEmpty {
                                    o.str("vheight").ifEmpty { o.str("quality").ifEmpty { k } }
                                }
                            }
                        ),
                        k,
                        o,
                    )
                }
                .sortedByDescending { it.first }
                .toList()
        val seed = info.str("key_seed")
        // A broken rendition entry must not take down otherwise playable siblings.
        val renditions =
            rows.mapNotNull { (quality, _, o) ->
                runCatching {
                        var url = cleanUrl(o.str("main_url"))
                        if (seed.isNotEmpty()) url = MediaCrypto.decryptUrl(url, decode64(seed))
                        if (!url.startsWith("https://") && !url.startsWith("http://"))
                            return@runCatching null
                        Rendition(
                            quality,
                            o.str("codec_type").lowercase(),
                            dimension(o, "vwidth", "width"),
                            dimension(o, "vheight", "height"),
                            url,
                            o.str("spade_a").takeIf { it.isNotEmpty() }?.let(MediaCrypto::deriveKey),
                        )
                    }
                    .getOrNull()
            }
        if (renditions.isEmpty()) {
            if (rawRows.isNotEmpty() && rawRows.size == videoList.length() && rawRows.all {
                it.str("codec_type").lowercase() in setOf("bytevc2", "bvc2") && runCatching {
                    val url = if (seed.isBlank()) cleanUrl(it.str("main_url"))
                        else MediaCrypto.decryptUrl(cleanUrl(it.str("main_url")), decode64(seed))
                    url.startsWith("https://") || url.startsWith("http://")
                }.getOrDefault(false)
            }) throw IncompatibleStreamException()
            throw IOException("没有电视可播放的清晰度，请稍后再试或选择其他剧集")
        }
        return StreamLadder(renditions)
    }

    private fun dimension(o: JSONObject, vararg keys: String): Int? {
        for (key in keys) {
            val value = o.optInt(key, 0)
            if (value > 0) return value
        }
        return null
    }

    companion object {
        fun extractRouter(html: String): JSONObject {
            val marker = html.indexOf("_ROUTER_DATA")
            if (marker < 0) throw MissingRouterDataException()
            val first = html.indexOf('{', marker)
            if (first < 0) throw IOException("页面数据格式错误")
            var depth = 0
            var quoted = false
            var escaped = false
            for (i in first until html.length) {
                val ch = html[i]
                if (quoted) {
                    if (escaped) escaped = false
                    else if (ch == '\\') escaped = true else if (ch == '"') quoted = false
                    continue
                }
                when (ch) {
                    '"' -> quoted = true
                    '{',
                    '[' -> depth++
                    '}',
                    ']' -> {
                        depth--
                        if (depth == 0) return JSONObject(html.substring(first, i + 1))
                    }
                }
            }
            throw IOException("页面数据不完整")
        }

        fun qualityNumber(value: String): Int =
            Regex("2160|1440|1080|720|576|540|480|360").find(value)?.value?.toInt()
                ?: mapOf("1920" to 1080, "1280" to 720, "1024" to 576, "854" to 480, "640" to 360)[
                    value]
                ?: value.toIntOrNull()
                ?: 0
    }
}
