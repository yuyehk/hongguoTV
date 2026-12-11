// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlaybackException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackDecoderFailureTest {
    private fun failure(mime: String) = ExoPlaybackException.createForRenderer(
        IllegalStateException("fixture"), "fixture", 0, Format.Builder().setSampleMimeType(mime).build(),
        C.FORMAT_HANDLED, null, false, PlaybackException.ERROR_CODE_DECODING_FAILED)
    @Test fun audioDecoderFailureNeverPoisonsVideoCapabilities() {
        assertFalse(isVideoDecoderFailure(failure(MimeTypes.AUDIO_AAC)))
    }
    @Test fun videoFailureIsRecognizedWhileTransportTimeoutIsNot() {
        assertTrue(isVideoDecoderFailure(failure(MimeTypes.VIDEO_H265)))
        assertFalse(isVideoDecoderFailure(PlaybackException("timeout", null, PlaybackException.ERROR_CODE_TIMEOUT)))
    }
}
