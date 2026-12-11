// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import androidx.media3.common.PlaybackException
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.ExoPlaybackException

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun isVideoDecoderFailure(problem: Throwable): Boolean =
    problem is PlaybackException && IncompatibleSkipBudget.codecError(problem.errorCode) &&
        (problem !is ExoPlaybackException || problem.type == ExoPlaybackException.TYPE_RENDERER &&
            problem.rendererFormat?.sampleMimeType?.let(MimeTypes::isVideo) == true)
