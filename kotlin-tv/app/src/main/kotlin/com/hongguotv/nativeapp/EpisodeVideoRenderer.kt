// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.media.MediaCodecInfo.CodecProfileLevel
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer

/** Keep the declared bitstream unchanged. Only the known overstated Main@6.2 level may
 * be ignored for an otherwise capable software decoder, never a secure or tunneled path. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class EpisodeVideoRenderer(
    private val appContext: Context,
    builder: MediaCodecVideoRenderer.Builder,
) : MediaCodecVideoRenderer(builder) {
    private companion object {
        val mainLevel62 = Regex("""(?:hvc1|hev1)\.1\.[0-9a-f]+\.L186(?:\.[0-9a-f]{1,2})*""", RegexOption.IGNORE_CASE)
    }

    private fun eligible(format: Format): Boolean =
        format.sampleMimeType == MimeTypes.VIDEO_H265 && format.drmInitData == null &&
            format.cryptoType == C.CRYPTO_TYPE_NONE && mainLevel62.matches(format.codecs.orEmpty()) &&
            format.colorInfo?.colorTransfer != C.COLOR_TRANSFER_HLG &&
            format.colorInfo?.colorTransfer != C.COLOR_TRANSFER_ST2084 &&
            minOf(format.width, format.height) in 1..1080 && maxOf(format.width, format.height) <= 1920 &&
            format.frameRate.isFinite() && format.frameRate <= 30f

    private fun supportsMain(codec: MediaCodecInfo, format: Format): Boolean {
        if (!DecoderPolicy.isSoftware(codec) || codec.secure || codec.tunneling ||
            codec.mimeType != MimeTypes.VIDEO_H265) return false
        return runCatching {
            codec.profileLevels.any { it.profile == CodecProfileLevel.HEVCProfileMain } &&
                codec.isFormatFunctionallySupported(appContext, format) &&
                codec.isVideoSizeAndRateSupported(format.width, format.height,
                    if (format.frameRate > 0) format.frameRate.toDouble() else 30.0)
        }.getOrDefault(false)
    }

    override fun supportsFormat(selector: MediaCodecSelector, format: Format): Int {
        val normal = super.supportsFormat(selector, format)
        if (RendererCapabilities.getFormatSupport(normal) != C.FORMAT_EXCEEDS_CAPABILITIES ||
            !eligible(format)) return normal
        val alternatives = selector.getDecoderInfos(MimeTypes.VIDEO_H265, false, false)
        return if (alternatives.any { supportsMain(it, format) })
            RendererCapabilities.create(C.FORMAT_HANDLED) else normal
    }

    override fun getDecoderInfos(selector: MediaCodecSelector, format: Format,
        requiresSecureDecoder: Boolean): List<MediaCodecInfo> {
        val codecs = super.getDecoderInfos(selector, format, requiresSecureDecoder)
        if (requiresSecureDecoder || !eligible(format) || codecs.none { supportsMain(it, format) }) return codecs
        // Do not move a tolerated software decoder ahead of a fully supported hardware decoder.
        return codecs.sortedBy {
            when {
                runCatching { it.isFormatSupported(appContext, format) }.getOrDefault(false) -> 0
                supportsMain(it, format) -> 1
                else -> 2
            }
        }
    }
}
