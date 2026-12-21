// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import org.json.JSONObject

/** A reading-directory rejection does not establish that the video has been removed. */
class EpisodeDirectoryUnavailableException :
    IOException("该剧暂不支持获取完整分集（错误码 101104），请先观看其他剧集。")

/** Ordered, complete episode IDs; never replace saved identities with website preview IDs. */
internal object EpisodeDirectory {
    private val numericId = Regex("[0-9]{1,30}")
    private val publishedCount = Regex("(?:全|共|更新至)\\s*(\\d+)\\s*集")

    fun badgeCount(badge: String): Int =
        publishedCount.find(badge)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    fun expectedCount(detail: JSONObject): Int = maxOf(
        0,
        detail.optInt("episode_cnt", 0),
        detail.optJSONObject("series_episode_info")?.optInt("episode_cnt", 0) ?: 0,
    )

    fun fromWeb(detail: JSONObject): List<String>? {
        val rows = detail.optJSONArray("vid_list") ?: return null
        val ids = (0 until rows.length()).map { rows.opt(it) as? String ?: "" }
        return ids.takeIf { valid(it, expectedCount(detail)) }
    }

    fun parse(body: String, expectedCount: Int): List<String> {
        val root = try { JSONObject(body) } catch (_: org.json.JSONException) {
            throw IOException("完整分集响应格式异常")
        }
        val success = when {
            root.has("code") -> root.optInt("code", -1) == 0
            root.has("Code") -> root.optInt("Code", -1) == 0
            else -> root.optString("message").equals("SUCCESS", ignoreCase = true)
        }
        if (!success) {
            val code = if (root.has("code")) root.optInt("code", -1) else root.optInt("Code", -1)
            if (code == 101104) throw EpisodeDirectoryUnavailableException()
            throw IOException("完整分集接口暂不可用")
        }
        val rows = root.optJSONObject("data")?.optJSONArray("item_data_list")
            ?: throw IOException("完整分集数据缺失或异常")
        val ids = (0 until rows.length()).map { rows.optJSONObject(it)?.opt("item_id") as? String ?: "" }
        if (!valid(ids, expectedCount)) throw IOException("完整分集数据缺失或异常")
        return ids
    }

    private fun valid(ids: List<String>, expectedCount: Int): Boolean =
        ids.isNotEmpty() && ids.size >= expectedCount &&
            ids.all { it.matches(numericId) } && ids.distinct().size == ids.size
}
