// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.media.MediaCodecInfo.CodecProfileLevel
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.video.VideoRendererEventListener
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class HevcSoftwarePortTest {
    private val format = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265)
        .setCodecs("hvc1.1.6.L186").setWidth(1920).setHeight(1080).setFrameRate(30f).build()

    private fun renderer(hardware: Boolean = false, vendor: Boolean = false): RendererCapabilities {
        val caps = android.media.MediaCodecInfo.CodecCapabilities.createFromProfileLevel(
            MimeTypes.VIDEO_H265, CodecProfileLevel.HEVCProfileMain, CodecProfileLevel.HEVCMainTierLevel41)
        val codec = MediaCodecInfo.newInstance(if (vendor) "OMX.vendor.hevc" else "OMX.google.hevc.decoder",
            MimeTypes.VIDEO_H265, MimeTypes.VIDEO_H265, caps, hardware, false, vendor, false, false)
        val factory = TvPlaybackBuffer.renderers(RuntimeEnvironment.getApplication(), EpisodeRenderTiming())
            .setMediaCodecSelector { mime, secure, tunnel ->
                if (mime == MimeTypes.VIDEO_H265 && !secure && !tunnel) listOf(codec) else emptyList()
            }
        val renderers = factory.createRenderers(Handler(Looper.getMainLooper()),
            object : VideoRendererEventListener {}, object : AudioRendererEventListener {}, {}, {})
        return renderers.single { it.trackType == C.TRACK_TYPE_VIDEO }.capabilities
    }

    @Test fun unflaggedPlatformSoftwareHevcCanPlayKnownOverstatedMainLevel() {
        val video = renderer()
        assertEquals(C.FORMAT_HANDLED, RendererCapabilities.getFormatSupport(video.supportsFormat(format)))
    }

    @Test fun softwareToleranceDoesNotHideOtherIncompatibilities() {
        val video = renderer()
        for (invalid in listOf(format.buildUpon().setWidth(3840).setHeight(2160).build(),
            format.buildUpon().setCodecs("hvc1.2.4.L186").build(), format.buildUpon().setFrameRate(60f).build(),
            format.buildUpon().setCodecs("hvc1.1.6.L180").build(),
            format.buildUpon().setColorInfo(ColorInfo.Builder().setColorTransfer(C.COLOR_TRANSFER_HLG).build()).build(),
            format.buildUpon().setColorInfo(ColorInfo.Builder().setColorTransfer(C.COLOR_TRANSFER_ST2084).build()).build())) {
            assertNotEquals(C.FORMAT_HANDLED, RendererCapabilities.getFormatSupport(video.supportsFormat(invalid)))
        }
        assertNotEquals(C.FORMAT_HANDLED, RendererCapabilities.getFormatSupport(renderer(true, true).supportsFormat(format)))
        assertNotEquals(C.FORMAT_HANDLED, RendererCapabilities.getFormatSupport(renderer(false, true).supportsFormat(format)))
    }
}
