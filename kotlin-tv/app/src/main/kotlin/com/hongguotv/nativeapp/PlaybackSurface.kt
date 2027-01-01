// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.media.MediaCodecList
import android.view.LayoutInflater
import androidx.media3.ui.PlayerView

/** MStar's hardware video plane can stay black even while decoded audio plays. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object PlaybackSurface {
    fun needsTexture(name: String, encoder: Boolean, types: Array<String>): Boolean =
        !encoder && name.startsWith("OMX.MS.") && types.any { it.startsWith("video/") }

    // The platform already caches its list. Re-evaluate it for each new playback view so
    // an early empty query (e.g. while the codec service starts) cannot pin a wrong surface.
    private fun needsTexture(): Boolean = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any {
            it.name.startsWith("OMX.MS.") && needsTexture(it.name, it.isEncoder, it.supportedTypes)
        }
    }.getOrDefault(false)

    fun playerView(context: Context): PlayerView =
        if (needsTexture()) LayoutInflater.from(context)
            .inflate(R.layout.texture_player, null, false) as PlayerView
        else PlayerView(context)
}
