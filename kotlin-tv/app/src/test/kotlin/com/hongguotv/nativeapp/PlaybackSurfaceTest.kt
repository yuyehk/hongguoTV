// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.junit.Assert.*
import org.junit.Test

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackSurfaceTest {
    @Test fun onlyMstarVideoDecodersOverrideTheDefaultSurface() {
        val video = arrayOf("video/hevc")
        assertTrue(PlaybackSurface.needsTexture("OMX.MS.HEVC.Decoder", false, video))
        assertFalse(PlaybackSurface.needsTexture("OMX.MS.HEVC.Encoder", true, video))
        assertFalse(PlaybackSurface.needsTexture("OMX.MS.AAC.Decoder", false, arrayOf("audio/aac")))
        assertFalse(PlaybackSurface.needsTexture("OMX.MSTAR.HEVC.Decoder", false, video))
        assertFalse(PlaybackSurface.needsTexture("c2.android.hevc.decoder", false, video))
    }
}
