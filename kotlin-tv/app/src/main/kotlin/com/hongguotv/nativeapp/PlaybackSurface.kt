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

    private val texture by lazy {
        runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any {
                needsTexture(it.name, it.isEncoder, it.supportedTypes)
            }
        }.getOrDefault(false)
    }

    fun playerView(context: Context, useTexture: Boolean = texture): PlayerView =
        if (useTexture) LayoutInflater.from(context)
            .inflate(R.layout.texture_player, null, false) as PlayerView
        else PlayerView(context)
}
