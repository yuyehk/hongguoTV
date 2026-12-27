// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.os.Build
import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.mediacodec.DefaultMediaCodecAdapterFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.metadata.MetadataOutput
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.video.VideoRendererEventListener

/** One shared player allocator bounds the current episode and its prepared successor. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object TvPlaybackBuffer {
    const val TARGET_BYTES = 12 * 1024 * 1024
    const val NEXT_DURATION_US = 3_000_000L
    const val LOAD_CHECK_BYTES = 128 * 1024
    private const val NEXT_READY_US = 12_000_000L
    private const val EARLY_VIDEO_US = 83_000L

    // Queued sources expire after 120s. Plan in wall time so fast playback cannot
    // borrow bandwidth from the current episode when only a few seconds remain buffered.
    fun canWarmNext(remainingMs: Long, bufferedMs: Long, speed: Float,
        fullHd: Boolean = false, underPressure: Boolean = false): Boolean {
        if (remainingMs <= 0 || speed <= 0f || !speed.isFinite()) return false
        // Reserve one normal network timeout for the successor even after an audio gap.
        // The last part of a fully buffered episode needs no additional bandwidth.
        val window = when {
            underPressure -> 22_000
            fullHd -> 45_000
            else -> 90_000
        }
        val reserve = if (fullHd && remainingMs > 22_000 * speed) 25_000 else 12_000
        return remainingMs <= window * speed && (bufferedMs >= remainingMs || bufferedMs >= reserve * speed)
    }

    // A decoder/audio stall can report BUFFERING even with tens of seconds of media ready.
    // Dropping a prepared item then wastes the next episode and forces another download.
    fun shouldYieldNext(remainingMs: Long, bufferedMs: Long, speed: Float): Boolean =
        remainingMs <= 0 || (bufferedMs < remainingMs && bufferedMs < 5_000 * speed)

    // Once the current item is cached through the end, Media3 loads its successor as a
    // regular period. Its negative position is the unplayed time in the current item.
    fun withinQueueBudget(positionUs: Long, totalBufferedUs: Long, speed: Float): Boolean {
        if (positionUs >= 0 || positionUs == C.TIME_UNSET || positionUs == C.TIME_END_OF_SOURCE) return true
        val queuedUs = totalBufferedUs + positionUs
        val targetUs = if (-positionUs > NEXT_READY_US * speed) NEXT_DURATION_US else NEXT_READY_US
        return queuedUs < targetUs * speed.coerceAtLeast(1f)
    }

    fun useSynchronousAac(sdk: Int, mime: String?, softwareOnly: Boolean, protectedPath: Boolean): Boolean =
        sdk >= 31 && mime == MimeTypes.AUDIO_AAC && softwareOnly && !protectedPath

    @androidx.annotation.OptIn(androidx.media3.common.util.ExperimentalApi::class)
    fun renderers(context: Context, timing: EpisodeRenderTiming): DefaultRenderersFactory = object : DefaultRenderersFactory(context) {
        override fun createRenderers(
            eventHandler: Handler,
            videoRendererEventListener: VideoRendererEventListener,
            audioRendererEventListener: AudioRendererEventListener,
            textRendererOutput: TextOutput,
            metadataRendererOutput: MetadataOutput,
        ): Array<Renderer> = super.createRenderers(eventHandler, videoRendererEventListener,
            audioRendererEventListener, textRendererOutput, metadataRendererOutput).also(timing::configure)

        override fun buildVideoRenderers(
            context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector,
            enableDecoderFallback: Boolean, eventHandler: Handler, eventListener: VideoRendererEventListener,
            allowedVideoJoiningTimeMs: Long, out: ArrayList<Renderer>,
        ) {
            if (extensionRendererMode != EXTENSION_RENDERER_MODE_OFF) {
                super.buildVideoRenderers(context, extensionRendererMode, mediaCodecSelector,
                    enableDecoderFallback, eventHandler, eventListener, allowedVideoJoiningTimeMs, out)
                return
            }
            val builder = MediaCodecVideoRenderer.Builder(context)
                .setMediaCodecSelector(mediaCodecSelector).setCodecAdapterFactory(getCodecAdapterFactory())
                .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs).setEnableDecoderFallback(enableDecoderFallback)
                .setEventHandler(eventHandler).setEventListener(eventListener)
                .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY)
                .setEarlySchedulingThresholdUs(EARLY_VIDEO_US).setEnableDurationToProgressUs(true)
            out += EpisodeVideoRenderer(context.applicationContext, builder)
        }

        override fun getCodecAdapterFactory(): MediaCodecAdapter.Factory {
            val platform = super.getCodecAdapterFactory()
            val audio = DefaultMediaCodecAdapterFactory(context).forceDisableAsynchronous()
            return MediaCodecAdapter.Factory { config ->
                val info = config.codecInfo
                val direct = useSynchronousAac(Build.VERSION.SDK_INT, config.format.sampleMimeType,
                    info.softwareOnly, config.crypto != null || info.secure || info.tunneling)
                android.util.Log.i("HongguoTV", "Codec adapter=${info.name} hardware=${info.hardwareAccelerated} directAac=$direct")
                // Keep video on Media3's platform adapter. For plain software AAC, avoid
                // two additional callback/queueing threads competing to feed the sink.
                (if (direct) audio else platform).createAdapter(config)
            }
        }

        override fun buildAudioSink(
            context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean,
        ): AudioSink = DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
            // Reserve one second for short scheduling gaps on busy devices. Encoded passthrough
            // and offload retain the Media3 defaults.
            .setAudioOutputProvider(AudioTrackAudioOutputProvider.Builder(context)
                .setAudioTrackBufferSizeProvider(DefaultAudioTrackBufferSizeProvider.Builder()
                    .setTargetPcmBufferDurationUs(1_000_000).build())
                .build())
            .build().let(timing::observeSink)
    }.setEnableDecoderFallback(true)
        .setMediaCodecSelector(DecoderPolicy.selector(context, episode = true))
        // Queue roughly one more 30 fps frame with its original presentation timestamp.
        // Allow the renderer to report its next deadline instead of polling between frames.
        .setVideoRendererEarlySchedulingThresholdUs(EARLY_VIDEO_US)
        .setEnableMediaCodecVideoRendererDurationToProgressUs(true)

    fun create(): LoadControl {
        val control = DefaultLoadControl.Builder()
            .setAllocator(DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE))
            .setBufferDurationsMs(25_000, 45_000, 1_500, 4_000)
            .setTargetBufferBytes(TARGET_BYTES)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        return object : LoadControl {
            override fun onPrepared(playerId: PlayerId) = control.onPrepared(playerId)
            override fun onTracksSelected(parameters: LoadControl.Parameters, trackGroups: TrackGroupArray, trackSelections: Array<ExoTrackSelection?>) =
                control.onTracksSelected(parameters, trackGroups, trackSelections)
            override fun onStopped(playerId: PlayerId) = control.onStopped(playerId)
            override fun onReleased(playerId: PlayerId) = control.onReleased(playerId)
            override fun getAllocator(playerId: PlayerId) = control.getAllocator(playerId)
            override fun getBackBufferDurationUs(playerId: PlayerId) = control.getBackBufferDurationUs(playerId)
            override fun retainBackBufferFromKeyframe(playerId: PlayerId) = control.retainBackBufferFromKeyframe(playerId)
            override fun shouldContinueLoading(parameters: LoadControl.Parameters) =
                withinQueueBudget(parameters.playbackPositionUs, parameters.bufferedDurationUs, parameters.playbackSpeed) &&
                    control.shouldContinueLoading(parameters)
            override fun shouldStartPlayback(parameters: LoadControl.Parameters) = control.shouldStartPlayback(parameters)
            override fun shouldContinuePreloading(
                playerId: PlayerId,
                timeline: Timeline,
                mediaPeriodId: MediaSource.MediaPeriodId,
                bufferedDurationUs: Long,
            ): Boolean = bufferedDurationUs < NEXT_DURATION_US &&
                control.getAllocator(playerId).totalBytesAllocated < TARGET_BYTES &&
                control.shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)
        }
    }
}
