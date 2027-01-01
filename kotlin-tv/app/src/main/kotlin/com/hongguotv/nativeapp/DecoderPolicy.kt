// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import com.hongguotv.core.Rendition

internal enum class DecoderMode(val label: String) {
    AUTO("自动"), HARDWARE("硬件优先"), SOFTWARE("软件优先")
}

/** Preference changes ranking only: secure/tunneled queries and fallback candidates stay intact. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object DecoderPolicy {
    private fun preferences(context: Context) = context.applicationContext.getSharedPreferences("native-decoder-choice-v1", Context.MODE_PRIVATE)
    private fun mode(context: Context) = runCatching {
        DecoderMode.valueOf(preferences(context).getString("mode", DecoderMode.AUTO.name)!!)
    }.getOrDefault(DecoderMode.AUTO)

    fun modeLabel(context: Context) = mode(context).label

    fun videoMode(mode: DecoderMode, episode: Boolean): DecoderMode =
        if (episode && mode == DecoderMode.AUTO) DecoderMode.HARDWARE else mode

    fun <T> order(candidates: List<T>, mode: DecoderMode, accelerated: (T) -> Boolean = { false },
        software: (T) -> Boolean): List<T> = when (mode) {
        DecoderMode.AUTO -> candidates
        DecoderMode.HARDWARE -> candidates.sortedBy { when {
            software(it) -> 2
            accelerated(it) -> 0
            else -> 1
        } }
        DecoderMode.SOFTWARE -> candidates.sortedBy { if (software(it)) 0 else 1 }
    }

    // Some Android OMX stores omit softwareOnly for platform codecs (e.g. OMX.google).
    fun isSoftware(info: MediaCodecInfo) =
        info.softwareOnly || (!info.hardwareAccelerated && !info.vendor)

    fun missingSoftwareDecoder(context: Context, failure: Throwable): Boolean {
        if (mode(context) != DecoderMode.SOFTWARE || !isVideoDecoderFailure(failure)) return false
        val format = (failure as? androidx.media3.exoplayer.ExoPlaybackException)?.rendererFormat ?: return false
        val mime = format.sampleMimeType ?: return false
        return runCatching {
            MediaCodecSelector.DEFAULT.getDecoderInfos(mime, false, false)
                .none { isSoftware(it) && it.isFormatSupported(context, format) }
        }.getOrDefault(false)
    }

    fun selector(context: Context, episode: Boolean = false): MediaCodecSelector {
        val selected = videoMode(mode(context), episode)
        return MediaCodecSelector { mime, secure, tunneling ->
            val codecs = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling)
            if (secure || tunneling || !MimeTypes.isVideo(mime)) codecs
            else order(codecs, selected, { it.hardwareAccelerated }, ::isSoftware)
        }
    }

    // A hint for equivalent Full HD sources only. Older devices may not report acceleration.
    fun episodeHardwarePreference(context: Context): ((Rendition) -> Boolean)? =
        if (mode(context) == DecoderMode.SOFTWARE) null else ::hasHardware

    private fun hasHardware(rendition: Rendition): Boolean {
        val mime = CodecCapabilities.mime(rendition.codec) ?: return false
        val width = rendition.width?.takeIf { it > 0 } ?: return false
        val height = rendition.height?.takeIf { it > 0 } ?: return false
        return runCatching {
            MediaCodecSelector.DEFAULT.getDecoderInfos(mime, false, false).any {
                it.hardwareAccelerated && !isSoftware(it) &&
                    it.isVideoSizeAndRateSupported(width, height, -1.0)
            }
        }.getOrDefault(false)
    }

    fun showChooser(activity: Activity, onChanged: () -> Unit) {
        val selected = mode(activity)
        AlertDialog.Builder(activity)
            .setTitle("视频解码器 · 软件解码可能更耗资源")
            .setSingleChoiceItems(DecoderMode.entries.map { it.label }.toTypedArray(), selected.ordinal) { dialog, index ->
                val chosen = DecoderMode.entries[index]
                dialog.dismiss()
                if (chosen != selected) {
                    preferences(activity).edit().putString("mode", chosen.name).apply()
                    CodecCapabilities.resetLearned()
                    onChanged()
                }
            }
            .setNegativeButton("取消", null).show()
    }
}
