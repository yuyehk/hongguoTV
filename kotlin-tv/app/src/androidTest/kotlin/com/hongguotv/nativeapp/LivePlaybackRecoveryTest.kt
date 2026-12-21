package com.hongguotv.nativeapp

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Format
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hongguotv.core.ContentRepository
import com.hongguotv.core.CloudProgress
import com.hongguotv.core.Detail
import com.hongguotv.core.Series
import com.hongguotv.core.SleepTimer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Opt-in, real-media acceptance: -e livePlaybackRecovery true.
 * Run only an isolated debug build with applicationId com.hongguotv.nativeapp.localrecovery01115.
 * No repository/transport replacement, seek, speed-up, website playback or synthetic media is used.
 * The test invokes the existing episode-selection entry point after resolving real catalog metadata.
 * Its result is local emulator evidence, never evidence about the user's TV or retained TV account.
 */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class LivePlaybackRecoveryTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val events = Collections.synchronizedList(mutableListOf<JSONObject>())
    private var activity: MainActivity? = null
    private val epoch = SystemClock.elapsedRealtime()
    private var passed = false

    private fun <T> ui(action: () -> T): T {
        val result = AtomicReference<T>()
        val failure = AtomicReference<Throwable>()
        instrumentation.runOnMainSync {
            try { result.set(action()) } catch (error: Throwable) { failure.set(error) }
        }
        failure.get()?.let { throw it }
        return result.get()
    }

    private fun field(name: String): Any? = MainActivity::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.get(activity)

    private fun event(name: String, vararg values: Pair<String, Any>) {
        val row = JSONObject().put("event", name).put("elapsedMs", SystemClock.elapsedRealtime() - epoch)
        values.forEach { (key, value) -> row.put(key, value) }
        events.add(row)
        Log.i(TAG, row.toString())
    }

    private fun openLiveDetail(repository: ContentRepository, query: String, id: String): Detail {
        val selected = (1..3).asSequence().flatMap { repository.searchAll(query, it).items.asSequence() }
            .firstOrNull { it.id == id } ?: error("Requested series is absent from the live catalog")
        ui {
            MainActivity::class.java.getDeclaredMethod("openDetail", Series::class.java,
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
                CloudProgress::class.java, Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(activity, selected, false, false, null, false)
        }
        val deadline = SystemClock.elapsedRealtime() + 90000
        while (SystemClock.elapsedRealtime() < deadline) {
            val loaded = ui { field("detail") as? Detail }
            if (loaded?.series?.id == id) return loaded
            Thread.sleep(100)
        }
        error("App detail screen did not load the selected live series")
    }

    private fun resolveDetail(repository: ContentRepository): Detail {
        // Catalog access only supplies the actual series/episode IDs; video uses App native APIs.
        // Keep the previously accepted IDs; the live catalog now names this series 全球试炼第七季.
        val detail = openLiveDetail(repository, "全球试炼", SERIES)
        assertTrue("Live catalog must identify the seventh season",
            detail.series.title.contains("第七季") || detail.series.title.contains("第7季"))
        assertTrue("Live catalog must contain the complete published season, not just a playable pair",
            detail.episodes.size >= 155)
        assertEquals("Live catalog must not contain duplicate episode IDs",
            detail.episodes.size, detail.episodes.toSet().size)
        assertTrue("Live catalog must resolve every episode to a numeric native playback ID",
            detail.episodes.all { it.matches(Regex("[1-9][0-9]{7,23}")) })
        assertEquals("Live catalog must confirm the requested first two episode IDs",
            listOf(FIRST, SECOND), detail.episodes.take(2))
        return detail
    }

    @Test fun firstEpisodeNaturallyEndsAndSecondPlays() {
        assumeTrue("Explicit live-media opt-in is required",
            InstrumentationRegistry.getArguments().getString("livePlaybackRecovery") == "true")
        val context = instrumentation.targetContext
        assertEquals("Never run this acceptance against the user's installed package", PACKAGE, context.packageName)
        assertTrue("An isolated debug build is required",
            context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        assertTrue("The isolated package must not contain account credentials",
            context.getSharedPreferences("cloud_account_secure", 0).all.isEmpty())

        var preferences: FeaturePreferences? = null
        var oldNextSeason = false
        var oldAutoSkip = false
        var oldSkip: FeatureSkipMark? = null
        var seriesId: String? = null
        var oldAutoNext = false
        var oldSpeed = 1f
        var oldQuality = 1080
        var settingsChanged = false
        try {
            activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            val loadDeadline = SystemClock.elapsedRealtime() + 30000
            while (!ui { (field("library") as Library).isLoaded }) {
                check(SystemClock.elapsedRealtime() < loadDeadline) { "Local library loading timed out" }
                Thread.sleep(50)
            }
            val repository = ui {
                MainActivity::class.java.getDeclaredMethod("invalidatePage").apply { isAccessible = true }.invoke(activity)
                assertFalse("The isolated package must remain signed out", (field("cloudAccount") as AccountController).signedIn)
                field("repository") as ContentRepository
            }
            val reported = openLiveDetail(repository, "贴地武夫", "7711686067681758270")
            assertTrue("Reported series must recover its complete directory", reported.episodes.size >= 655)
            assertEquals(listOf("7711686075948747800", "7711686075613203480"), reported.episodes.take(2))
            event("reported-detail-recovered", "seriesId" to reported.series.id,
                "episodeCount" to reported.episodes.size, "title" to reported.series.title)
            val detail = resolveDetail(repository)
            seriesId = detail.series.id
            event("catalog-confirmed", "seriesId" to detail.series.id, "first" to FIRST, "second" to SECOND,
                "episodeCount" to detail.episodes.size, "title" to detail.series.title)
            ui {
                val library = field("library") as Library
                oldAutoNext = library.autoNext
                oldSpeed = library.playbackSpeed
                oldQuality = library.maxQuality
                preferences = FeaturePreferences(context)
                oldNextSeason = preferences!!.nextSeason
                oldAutoSkip = preferences!!.autoSkipIncompatible
                oldSkip = preferences!!.skip(detail.series.id)
                settingsChanged = true
                library.autoNext = true
                library.playbackSpeed = 1f
                library.maxQuality = 1080
                preferences!!.nextSeason = false
                preferences!!.autoSkipIncompatible = false
                preferences!!.setSkip(detail.series.id, 0, 0)
                (field("sleepTimer") as SleepTimer).cancel()
                MainActivity::class.java.getDeclaredField("detail").apply { isAccessible = true }.set(activity, detail)
                MainActivity::class.java.getDeclaredMethod("playEpisode", Int::class.javaPrimitiveType,
                    Long::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }.invoke(activity, 0, 0L, true, false, false)
                event("requested", "episodeId" to FIRST, "positionMs" to 0, "speed" to 1, "fixedQuality" to 1080)
            }

            val seenPlayers = Collections.newSetFromMap(IdentityHashMap<ExoPlayer, Boolean>())
            val firstFrame = AtomicLong(-1)
            val secondFrame = AtomicLong(-1)
            val firstFrameCount = AtomicLong()
            val secondFrameCount = AtomicLong()
            val unexpectedSize = AtomicReference<String?>(null)
            var firstDuration = 0L
            var firstMaximum = 0L
            var firstObservedPosition: Long? = null
            var tailStartPosition: Long? = null
            var tailInitialFrames = 0L
            var tailLatestFrames = 0L
            var tailDecodedPosition = 0L
            var tailGrowingSamples = 0
            var naturalBoundary = false
            var endedFirst = false
            var forbiddenSeek = false
            var playerFailure: String? = null
            var lastReport = 0L
            var lastEpisode = ""
            var lastPosition = 0L
            var lastSampleAt = SystemClock.elapsedRealtime()
            val deadline = SystemClock.elapsedRealtime() + 600000
            while (SystemClock.elapsedRealtime() < deadline) {
                val complete = ui {
                    check(field("playError") != true) { "Production playback reported an error" }
                    val player = field("player") as? ExoPlayer ?: return@ui false
                    if (seenPlayers.add(player)) {
                        val frameEpisode = AtomicReference(player.currentMediaItem?.mediaId.orEmpty())
                        player.addAnalyticsListener(object : AnalyticsListener {
                            override fun onRendererReadyChanged(eventTime: AnalyticsListener.EventTime, rendererIndex: Int,
                                rendererTrackType: Int, isRendererReady: Boolean) {
                                event("renderer-ready", "episodeId" to frameEpisode.get(), "index" to rendererIndex,
                                    "trackType" to rendererTrackType, "ready" to isRendererReady,
                                    "positionMs" to eventTime.currentPlaybackPositionMs,
                                    "currentBufferedMs" to player.bufferedPosition - player.currentPosition)
                            }

                            override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
                                event("dropped-frames", "episodeId" to frameEpisode.get(), "count" to droppedFrames,
                                    "intervalMs" to elapsedMs, "positionMs" to eventTime.currentPlaybackPositionMs,
                                    "bufferedMs" to eventTime.totalBufferedDurationMs)
                            }
                            override fun onAudioUnderrun(eventTime: AnalyticsListener.EventTime, bufferSize: Int,
                                bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
                                event("audio-underrun", "positionMs" to eventTime.currentPlaybackPositionMs,
                                    "audioBufferMs" to bufferSizeMs, "audioBufferBytes" to bufferSize,
                                    "currentBufferedMs" to (player.bufferedPosition - player.currentPosition).coerceAtLeast(0),
                                    "bufferedMs" to eventTime.totalBufferedDurationMs, "sinceFeedMs" to elapsedSinceLastFeedMs)
                            }
                            override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String,
                                initializedTimestampMs: Long, initializationDurationMs: Long) {
                                event("video-decoder", "name" to decoderName, "initMs" to initializationDurationMs)
                            }
                            override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String,
                                initializedTimestampMs: Long, initializationDurationMs: Long) {
                                event("audio-decoder", "name" to decoderName, "initMs" to initializationDurationMs)
                            }
                            override fun onAudioInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format,
                                decoderReuseEvaluation: DecoderReuseEvaluation?) {
                                event("audio-format", "mime" to format.sampleMimeType.orEmpty(),
                                    "sampleRate" to format.sampleRate, "channels" to format.channelCount)
                            }
                            override fun onVideoInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format,
                                decoderReuseEvaluation: DecoderReuseEvaluation?) {
                                event("video-format", "mime" to format.sampleMimeType.orEmpty(), "width" to format.width,
                                    "height" to format.height, "fps" to format.frameRate, "bitrate" to format.bitrate)
                            }
                        })
                        player.addListener(object : Player.Listener {
                            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                                frameEpisode.set(mediaItem?.mediaId.orEmpty())
                                event("media-item", "episodeId" to frameEpisode.get(), "reason" to reason)
                            }
                            override fun onPlaybackStateChanged(state: Int) {
                                event("native-state", "state" to state, "episodeId" to frameEpisode.get(),
                                    "currentBufferedMs" to (player.bufferedPosition - player.currentPosition).coerceAtLeast(0),
                                    "positionMs" to player.currentPosition, "bufferedMs" to player.totalBufferedDuration)
                                if (state == Player.STATE_ENDED && player.currentMediaItem?.mediaId == FIRST) {
                                    endedFirst = true
                                    firstMaximum = maxOf(firstMaximum, player.currentPosition)
                                    event("native-ended", "episodeId" to FIRST, "positionMs" to player.currentPosition)
                                }
                            }
                            override fun onPlayerError(error: PlaybackException) {
                                playerFailure = error.errorCodeName // Never record URLs, headers or nested causes.
                            }
                            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo,
                                newPosition: Player.PositionInfo, reason: Int) {
                                if (reason == Player.DISCONTINUITY_REASON_SEEK) forbiddenSeek = true
                                if (oldPosition.mediaItem?.mediaId == FIRST && newPosition.mediaItem?.mediaId == SECOND) {
                                    naturalBoundary = reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION
                                    firstMaximum = maxOf(firstMaximum, oldPosition.positionMs)
                                    event("boundary", "automatic" to naturalBoundary, "oldPositionMs" to oldPosition.positionMs,
                                        "newPositionMs" to newPosition.positionMs, "reason" to reason)
                                }
                            }
                        })
                        player.setVideoFrameMetadataListener { _, _, format, _ ->
                            if (format.width != 1920 || format.height != 1080) {
                                unexpectedSize.compareAndSet(null, "${format.width}x${format.height}")
                            }
                            val now = SystemClock.elapsedRealtime()
                            when (frameEpisode.get()) {
                                FIRST -> {
                                    firstFrameCount.incrementAndGet()
                                    if (firstFrame.compareAndSet(-1, now)) event("first-observed-frame", "episodeId" to FIRST,
                                        "width" to format.width, "height" to format.height)
                                }
                                SECOND -> {
                                    secondFrameCount.incrementAndGet()
                                    if (secondFrame.compareAndSet(-1, now)) event("first-observed-frame", "episodeId" to SECOND,
                                        "width" to format.width, "height" to format.height)
                                }
                            }
                        }
                    }
                    check(playerFailure == null) { "Media3 error: $playerFailure" }
                    check(!forbiddenSeek) { "A seek occurred during natural-playback acceptance" }
                    check(unexpectedSize.get() == null) { "Unexpected video size ${unexpectedSize.get()}" }
                    check(player.playbackParameters.speed == 1f) { "Playback speed changed" }
                    val id = player.currentMediaItem?.mediaId.orEmpty()
                    val position = player.currentPosition
                    val now = SystemClock.elapsedRealtime()
                    if (id == lastEpisode) {
                        check(position <= lastPosition + (now - lastSampleAt) + 1500) { "Playback clock jumped forward" }
                    }
                    lastEpisode = id
                    lastPosition = position
                    lastSampleAt = now
                    if (id == FIRST) {
                        if (firstObservedPosition == null) firstObservedPosition = position
                        firstDuration = maxOf(firstDuration, player.duration)
                        firstMaximum = maxOf(firstMaximum, position)
                        if (firstDuration > 0 && position >= firstDuration - 10000) {
                            val frames = firstFrameCount.get()
                            if (tailStartPosition == null) {
                                tailStartPosition = position
                                tailInitialFrames = frames
                                tailDecodedPosition = position
                                event("tail-frame-observation", "positionMs" to position, "decodedFrames" to frames)
                            } else if (frames > tailLatestFrames && position > tailDecodedPosition) {
                                tailGrowingSamples++
                                tailDecodedPosition = position
                            }
                            tailLatestFrames = frames
                        }
                    }
                    if (now - lastReport >= 10000) {
                        val counters = player.videoDecoderCounters?.also { it.ensureUpdated() }
                        val audio = player.audioDecoderCounters?.also { it.ensureUpdated() }
                        event("progress", "episodeId" to id, "positionMs" to position,
                            "durationMs" to player.duration, "state" to player.playbackState,
                            "isPlaying" to player.isPlaying, "playlistItems" to player.mediaItemCount,
                            "prefetchAttempts" to (field("prefetchAttempts") as Int),
                            "metered" to (context.getSystemService(android.net.ConnectivityManager::class.java)?.isActiveNetworkMetered ?: true),
                            "currentBufferedMs" to (player.bufferedPosition - position).coerceAtLeast(0),
                            "bufferedMs" to player.totalBufferedDuration,
                            "audioRendered" to (audio?.renderedOutputBufferCount ?: 0),
                            "rendered" to (counters?.renderedOutputBufferCount ?: 0),
                            "dropped" to (counters?.droppedBufferCount ?: 0),
                            "skipped" to (counters?.skippedOutputBufferCount ?: 0),
                            "maxConsecutiveDropped" to (counters?.maxConsecutiveDroppedBufferCount ?: 0))
                        lastReport = now
                    }
                    id == SECOND && position >= 10000 && player.isPlaying && secondFrameCount.get() >= 10
                }
                if (complete) {
                    assertTrue("The first episode must start at 00:00", (firstObservedPosition ?: Long.MAX_VALUE) <= 1000)
                    assertTrue("The exact first episode must match its independently observed full duration",
                        kotlin.math.abs(firstDuration - FIRST_FULL_DURATION_MS) <= 1500)
                    assertTrue("The first episode must actually decode video", firstFrameCount.get() > 100)
                    assertTrue("Video decoding must continue across the final ten-second window",
                        tailGrowingSamples >= 2 && tailLatestFrames - tailInitialFrames >= 10 &&
                            tailDecodedPosition - (tailStartPosition ?: Long.MAX_VALUE) >= 5000)
                    assertTrue("Video frames must still advance near the actual episode tail",
                        tailDecodedPosition >= firstDuration - 1500)
                    assertTrue("Media3 must automatically advance the preloaded playlist", naturalBoundary)
                    assertEquals("Both episodes must use one player", 1, seenPlayers.size)
                    assertTrue("The first episode did not reach its actual tail", firstMaximum >= firstDuration - 1500)
                    assertTrue("Wall-clock duration must cover the full first episode",
                        secondFrame.get() - firstFrame.get() >= firstDuration - 2500)
                    ui {
                        val library = field("library") as Library
                        MainActivity::class.java.getDeclaredMethod("saveProgress", Boolean::class.javaPrimitiveType)
                            .apply { isAccessible = true }.invoke(activity, false)
                        library.flush()
                        val progress = library.snapshot().history.single { it.series.id == detail.series.id }
                        assertEquals("Local history must advance to episode 2", 1, progress.episodeIndex)
                        assertTrue("Local history must record episode 2 progress", progress.position >= 10000)
                    }
                    passed = true
                    event("PASS", "firstDurationMs" to firstDuration, "firstTailMs" to firstMaximum,
                        "firstDecodedFrames" to firstFrameCount.get(), "secondDecodedFrames" to secondFrameCount.get(),
                        "tailWindowStartMs" to (tailStartPosition ?: -1), "tailLastDecodedPositionMs" to tailDecodedPosition,
                        "tailDecodedFrames" to (tailLatestFrames - tailInitialFrames), "tailGrowingSamples" to tailGrowingSamples,
                        "naturalPlaylistTransition" to naturalBoundary, "nativeEndedTransition" to endedFirst,
                        "playersObserved" to seenPlayers.size)
                    break
                }
                Thread.sleep(100)
            }
            assertTrue("Timed out before full first episode and automatic second-episode playback", passed)
        } catch (failure: Throwable) {
            val safeMessage = failure.message.orEmpty().replace(Regex("https?://\\S+"), "[URL]").take(300)
            event("FAIL", "type" to failure.javaClass.simpleName, "message" to safeMessage)
            throw AssertionError("Live playback acceptance failed: ${failure.javaClass.simpleName}: $safeMessage")
        } finally {
            ui {
                if (settingsChanged) {
                    (field("library") as Library).apply { autoNext = oldAutoNext; playbackSpeed = oldSpeed; maxQuality = oldQuality }
                    preferences?.apply {
                        nextSeason = oldNextSeason
                        autoSkipIncompatible = oldAutoSkip
                        oldSkip?.let { setSkip(seriesId!!, it.introSeconds, it.outroSeconds) }
                    }
                }
                activity?.finish()
            }
            instrumentation.waitForIdleSync()
            val evidence = JSONObject().put("passed", passed).put("package", context.packageName)
                .put("scope", "Isolated local App native Media3 playback; not physical-TV acceptance")
                .put("events", synchronized(events) { JSONArray(events.toList()) })
            context.filesDir.resolve("live-playback-recovery.json").writeText(evidence.toString(2))
        }
    }

    private companion object {
        const val TAG = "LivePlaybackRecovery"
        const val PACKAGE = "com.hongguotv.nativeapp.localrecovery01115"
        const val SERIES = "7707078673207151678"
        const val FIRST = "7707465250475346969"
        const val SECOND = "7707465250475363353"
        // Same exact episode's completed native Media3 acceptance on 2026-11-28:
        // .tooling/playback-recheck-20261128/native-acceptance-20261128T124500Z/live-playback-recovery.json
        // Its PASS and natural boundary both recorded 158918 ms; reject shorter preview responses.
        const val FIRST_FULL_DURATION_MS = 158918L
    }
}
