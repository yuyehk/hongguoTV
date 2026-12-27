// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.util.Log
import com.hongguotv.core.ContentRepository
import com.hongguotv.core.PlaybackQuality
import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.Rendition
import com.hongguotv.core.VideoTracks
import com.hongguotv.core.RequestScope
import com.hongguotv.core.StreamLadder
import com.hongguotv.core.VideoRangeHttpException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.CancellationException
import okhttp3.OkHttpClient

internal class FullHdUnavailable : Exception("本集暂无可用的 1080P 线路")

internal class OpenedStream(
    val video: RemoteVideo,
    val rendition: Rendition?,
    val tiers: List<Rendition>,
    val track: VideoTracks.Track?,
)

private fun transientPreparationFailure(error: IOException) = when (error) {
    is VideoRangeHttpException -> error.status in setOf(408, 500, 502, 503, 504)
    is SocketTimeoutException, is java.net.SocketException, is java.io.EOFException,
    is java.net.UnknownHostException -> true
    is InterruptedIOException -> error.message == "timeout"
    else -> false
}

/** A temporary preparation deadline; it must never follow a successful stream into playback. */
private fun prepareVideo(video: RemoteVideo, initialBytes: Int, deadlineNanos: Long?) {
    if (deadlineNanos == null) {
        video.prepare(initialBytes)
        return
    }
    val remaining = deadlineNanos - System.nanoTime()
    if (remaining <= 0) throw SocketTimeoutException("可选清晰度准备超时")
    val gate = Any()
    var finished = false
    var expired = false
    val timer = Timer("optional-video-preparation", true)
    val timeout = object : TimerTask() {
        override fun run() = synchronized(gate) {
            if (!finished) {
                expired = true
                video.close()
            }
        }
    }
    try {
        timer.schedule(timeout, TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1))
        video.prepare(initialBytes)
        synchronized(gate) {
            // Cancel and successful ownership transfer are mutually exclusive with timeout.close.
            if (expired || System.nanoTime() >= deadlineNanos)
                throw SocketTimeoutException("可选清晰度准备超时")
            finished = true
        }
    } finally {
        synchronized(gate) { finished = true }
        timeout.cancel()
        timer.cancel()
    }
}

/**
 * Opens the first rendition the device can actually decode: select by API metadata, then verify the
 * coded size read from the MP4 header and step down the ladder on mismatch.
 */
internal fun openStream(
    http: OkHttpClient,
    repository: ContentRepository,
    id: String,
    maxQuality: Int,
    supportsRendition: (Rendition) -> Boolean,
    initialBytes: Int = 256 * 1024,
    allowIdentityRecovery: Boolean = true,
    requireFullHd: Boolean = false,
    hardwarePreference: ((Rendition) -> Boolean)? = null,
    stalledUrl: String? = null,
    supportsTrack: (VideoTracks.Track?) -> Boolean,
): OpenedStream? {
    val ladder = repository.streamLadder(id, allowIdentityRecovery, preferredQuality = maxQuality)
    val attempted = HashSet<String>()
    fun prepare(candidates: StreamLadder, tiers: List<Rendition>, deadlineNanos: Long? = null): OpenedStream? {
        // Metadata orders candidates, but the MP4 track is authoritative. An API's "1080P"
        // row can contain a playable 720P track, and a "720P" row can exceed the chosen limit.
        val preferred = candidates.playbackOrder(maxQuality, supportsRendition)
        val ordered = if (requireFullHd && hardwarePreference != null && preferred.size > 1) {
            val (accelerated, others) = preferred.partition {
                it.quality == 1080 && supportsRendition(it) && hardwarePreference(it)
            }
            accelerated + others
        } else preferred
        val sequence = ordered + candidates.renditions
        val stalledPath = stalledUrl?.substringBefore('?')
        val routes = if (requireFullHd && stalledPath != null) {
            sequence.sortedBy { it.url.substringBefore('?') == stalledPath }
        } else sequence
        var transportFailure: IOException? = null
        for (rendition in routes) {
            RequestScope.ensureActive()
            if (!attempted.add(rendition.url)) continue
            // Declared 1080P may turn out to be 720P. Skipping it is not a network retry.
            val retryingTransport = transportFailure != null
            val video = RemoteVideo(http, rendition.toStreamInfo())
            try {
                prepareVideo(video, initialBytes, deadlineNanos)
                RequestScope.ensureActive()
                val track = video.trackInfo()
                val codedQuality = track?.let { minOf(it.width, it.height).takeIf { size -> size > 0 } }
                val matches = if (requireFullHd) codedQuality == 1080 else codedQuality == null || codedQuality <= maxQuality
                if (matches && supportsTrack(track))
                    return OpenedStream(video, rendition, tiers, track)
                Log.i("HongguoTV", "Skipped ${rendition.quality}P ${rendition.codec}: coded ${track?.width}x${track?.height} outside playback limits")
                video.close()
            } catch (error: Exception) {
                video.close()
                RequestScope.ensureActive()
                // Only foreground Full HD may try a second URL after a transient failure.
                // This reuses the same model and never changes the user's quality ceiling.
                if (!requireFullHd || !allowIdentityRecovery || retryingTransport ||
                    error !is IOException || !transientPreparationFailure(error)) throw error
                transportFailure = error
            }
            if (retryingTransport) break
        }
        transportFailure?.let { throw it }
        return null
    }
    val tiers = ladder.renditions + ladder.qualityUpgrades
    if (requireFullHd) {
        require(maxQuality == 1080)
        // Full HD is the requested stream. Use the regular
        // transport timeout and verify the MP4 dimensions before it can enter the queue.
        val fullHd = tiers.filter { it.quality == 1080 || it.quality <= 0 }
        return prepare(StreamLadder(fullHd), tiers) ?: throw FullHdUnavailable()
    }
    // Probe Full HD with the same short deadline even when the first response contains it.
    val upgrades = if (allowIdentityRecovery && maxQuality >= 1080)
        tiers.filter { it.quality == maxQuality } else ladder.qualityUpgrades
    if (upgrades.isNotEmpty()) {
        val upgraded = try {
            prepare(StreamLadder(upgrades), tiers,
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_500))
        } catch (problem: Exception) {
            // A cancelled navigation/playback scope is not an optional quality failure.
            if (problem is InterruptedException) Thread.currentThread().interrupt()
            RequestScope.ensureActive()
            if (problem is CancellationException ||
                problem is InterruptedIOException && problem !is SocketTimeoutException &&
                    problem.message !in setOf("timeout", "deadline reached")) throw problem
            null
        }
        if (upgraded != null) return upgraded
    }
    val remaining = ladder.renditions.filterNot { it.url in attempted }
    if (remaining.isNotEmpty()) {
        prepare(StreamLadder(remaining), tiers)?.let { return it }
    } else if (upgrades.isNotEmpty()) {
        // A single-tier tab needs its lower-quality backup only if the media probe failed.
        // No registration or additional route chain on this bounded request.
        val backup = repository.streamLadder(id, allowIdentityRecovery = false)
        prepare(backup, tiers + backup.renditions)?.let { return it }
    }
    // A speculative next-episode request must not start another recovery. Transport errors above
    // propagate immediately; only a verified compatibility rejection can enter this one fallback.
    if (!allowIdentityRecovery) return null
    RequestScope.ensureActive()
    val fallback = repository.decoderFallbackLadder(id, supportsRendition) ?: return null
    return prepare(fallback, tiers + fallback.renditions)
}

/** Next manual retry tier: only offer a lower option than what was already attempted. */
internal fun nextLowerQuality(attempted: Int): Int? =
    PlaybackQuality.options.filter { it < attempted }.maxOrNull()

/**
 * Auto-downgrade is worth another attempt while budget remains and a strictly lower tier exists.
 */
internal fun shouldAutoDowngrade(
    attempts: Int,
    maxAttempts: Int,
    tiers: List<Rendition>,
    currentQuality: Int,
): Boolean =
    attempts < maxAttempts &&
        currentQuality > 0 &&
        tiers.any { it.quality in 1 until currentQuality }
